package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.RawSession.Outcome;
import com.bantero.support.RawSession.Selected;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실험 X6(RT-58~64·68 에 해당하는 SQL 수준 확인): B1 정리(claim 이 `QUEUED & attempt_count>=MAX` 를 잠그고 FAILED(ATTEMPTS_EXHAUSTED)로 전이)와 claim·낡은 워커의 경쟁.
 * MAX=2. 정리 대상은 직접 시딩한다(정상 경로에서는 생기지 않는 방어 상태). 문장은 실패 코드 제안서 §3(b) 의 pick·정리 형태다. 실험 전용이며 운영 코드가 아니다.
 */
class X6CleanupVsClaimRaceTest extends RExperimentBase {

    private static final int MAX = 2;
    private static final String PICK = """
            select id, attempt_count from ai_reply_jobs
             where status = 'QUEUED' and next_attempt_at <= now()
             order by next_attempt_at for no key update skip locked limit 1
            """;
    private static final String CLEAN = """
            update ai_reply_jobs set status = 'FAILED', failure_code = 'ATTEMPTS_EXHAUSTED', lease_until = null, updated_at = now()
             where id = ? and status = 'QUEUED' and attempt_count >= ?
            """;
    private static final String CLAIM_RETRY = """
            update ai_reply_jobs set status = 'RUNNING', attempt_count = attempt_count + 1, lease_until = now() + interval '90 seconds', updated_at = now()
             where id = ? and status = 'QUEUED' and attempt_count = ? and attempt_count < ?
            """;
    private static final String FENCED_TRANSIENT = """
            update ai_reply_jobs set status = 'QUEUED', lease_until = null, next_attempt_at = now() + interval '10 seconds', updated_at = now()
             where id = ? and status = 'RUNNING' and attempt_count = ?
            """;

    private UUID queuedAtMax(UUID trigger) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, created_at, updated_at)
                values (:id, :agent, :trigger, 'QUEUED', :a, now() - interval '1 second', now(), now())
                """).param("id", id).param("agent", AI).param("trigger", trigger).param("a", MAX).update();
        return id;
    }

    private UUID normalQueued(UUID trigger) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :trigger, 'QUEUED', 0, now() - interval '2 seconds', current_date, now(), now())
                """).param("id", id).param("agent", AI).param("trigger", trigger).update();
        return id;
    }

    private String state(UUID id) {
        return jdbc.sql("select status || ',attempt_count=' || attempt_count || ',failure_code=' || coalesce(failure_code, '-') from ai_reply_jobs where id = :id")
                .param("id", id).query(String.class).single();
    }

    @Test
    @DisplayName("X6-1: 두 claim 이 같은 정리 대상을 동시에 — 한쪽이 잠그고 정리하는 동안 다른 쪽 pick 은 대기 없이 건너뛰고(0행), 커밋 뒤 FAILED 가 한 번만 기록된다")
    void concurrentClaimsOnCleanupRow() throws Exception {
        Observations log = new Observations("X6-1");
        UUID job = queuedAtMax(triggers(1).get(0));
        try (RawSession a = session("claim A", log); RawSession b = session("claim B", log)) {
            Selected pickA = a.select("pick (정리 대상)", PICK);
            assertThat(pickA.rows()).hasSize(1);
            Outcome cleaned = a.update("정리 UPDATE → FAILED(ATTEMPTS_EXHAUSTED)", CLEAN, job, MAX);
            assertThat(cleaned.rows()).isEqualTo(1);
            long t0 = System.nanoTime();
            Selected pickB = b.select("pick (A 가 잠근 행, SKIP LOCKED)", PICK);
            log.note("claim B 의 pick 소요 %dms".formatted(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)));
            assertThat(pickB.sqlState()).as("락 대기 시간 초과(55P03) 없이 즉시 반환").isNull();
            assertThat(pickB.rows()).as("건너뜀").isEmpty();
            a.commit();
            b.commit();
            Selected pickB2 = b.select("pick (A 커밋 뒤)", PICK);
            assertThat(pickB2.rows()).isEmpty();
            b.commit();
        }
        log.note("최종 상태: " + state(job));
        assertThat(state(job)).isEqualTo("FAILED,attempt_count=2,failure_code=ATTEMPTS_EXHAUSTED");
    }

    @Test
    @DisplayName("X6-2: 정리 트랜잭션이 롤백되면 건너뛴 행은 다음 pick 에서 다시 후보가 되어 정리된다(건너뜀이 영구 잔류가 아님)")
    void rollbackLeavesRowForNextPoll() throws Exception {
        Observations log = new Observations("X6-2");
        UUID job = queuedAtMax(triggers(1).get(0));
        try (RawSession a = session("claim A", log); RawSession b = session("claim B", log)) {
            assertThat(a.select("pick", PICK).rows()).hasSize(1);
            assertThat(a.update("정리 UPDATE", CLEAN, job, MAX).rows()).isEqualTo(1);
            Selected skipped = b.select("pick (건너뜀)", PICK);
            assertThat(skipped.sqlState()).isNull();
            assertThat(skipped.rows()).isEmpty();
            b.commit();
            a.rollback();
            Selected next = b.select("pick (A 롤백 뒤)", PICK);
            assertThat(next.rows()).as("롤백된 행은 다시 후보").hasSize(1);
            assertThat(b.update("정리 UPDATE", CLEAN, job, MAX).rows()).isEqualTo(1);
            b.commit();
        }
        log.note("최종 상태: " + state(job));
        assertThat(state(job)).isEqualTo("FAILED,attempt_count=2,failure_code=ATTEMPTS_EXHAUSTED");
    }

    @Test
    @DisplayName("X6-3: 낡은 워커의 fenced Transient 는 정리 중·정리 후 QUEUED(a=MAX) 행에 0행이고 대기도 없다, 최종은 FAILED(ATTEMPTS_EXHAUSTED)")
    void staleTransientAgainstCleanupRow() throws Exception {
        Observations log = new Observations("X6-3");
        UUID job = queuedAtMax(triggers(1).get(0));
        try (RawSession cleaner = session("claim(정리)", log); RawSession stale = session("W1(낡은 워커 attempt 1)", log)) {
            assertThat(cleaner.select("pick", PICK).rows()).hasSize(1);
            assertThat(cleaner.update("정리 UPDATE(커밋 안 함)", CLEAN, job, MAX).rows()).isEqualTo(1);
            long t0 = System.nanoTime();
            Outcome during = stale.update("fenced Transient (정리 보류 중)", FENCED_TRANSIENT, job, 1);
            log.note("W1 소요 %dms".formatted(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)));
            assertThat(during.rows()).isEqualTo(0);
            cleaner.commit();
            Outcome after = stale.update("fenced Transient (정리 커밋 뒤)", FENCED_TRANSIENT, job, 1);
            assertThat(after.rows()).isEqualTo(0);
            stale.commit();
        }
        log.note("최종 상태: " + state(job));
        assertThat(state(job)).isEqualTo("FAILED,attempt_count=2,failure_code=ATTEMPTS_EXHAUSTED");
    }

    @Test
    @DisplayName("X6-4: 정리 대상 행을 잠근 동안 다른 claim 이 정상 행(a=0)을 막힘·교착 없이 claim 한다")
    void normalClaimNotBlockedByCleanup() throws Exception {
        Observations log = new Observations("X6-4");
        var t = triggers(2);
        UUID cleanup = queuedAtMax(t.get(0));
        UUID normal = normalQueued(t.get(1));
        seedBudget(java.time.LocalDate.now(java.time.ZoneOffset.UTC), 0, 0, 30);
        try (RawSession a = session("claim A(정리)", log); RawSession b = session("claim B(정상)", log)) {
            // 정리 대상이 가장 오래된 next_attempt_at 이 되도록 정상 행을 더 최근으로 둔다.
            jdbc.sql("update ai_reply_jobs set next_attempt_at = now() - interval '1 second' where id = :id").param("id", normal).update();
            jdbc.sql("update ai_reply_jobs set next_attempt_at = now() - interval '5 seconds' where id = :id").param("id", cleanup).update();
            Selected pickA = a.select("pick", PICK);
            assertThat(pickA.rows().get(0).get(0)).isEqualTo(cleanup);
            assertThat(a.update("정리 UPDATE(커밋 안 함)", CLEAN, cleanup, MAX).rows()).isEqualTo(1);
            long t0 = System.nanoTime();
            Selected pickB = b.select("pick (SKIP LOCKED)", PICK);
            assertThat(pickB.sqlState()).isNull();
            assertThat(pickB.rows()).hasSize(1);
            assertThat(pickB.rows().get(0).get(0)).isEqualTo(normal);
            Outcome claim = b.update("claim(attempt 0→1)", "update ai_reply_jobs set status='RUNNING', attempt_count=attempt_count+1, lease_until=now()+interval '90 seconds', reserved_budget_date=null, updated_at=now() where id=? and status='QUEUED' and attempt_count=0", normal);
            log.note("claim B 소요 %dms".formatted(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)));
            assertThat(claim.rows()).isEqualTo(1);
            b.commit();
            a.commit();
        }
        log.note("최종 상태: 정리=" + state(cleanup) + ", 정상=" + state(normal));
        assertThat(state(cleanup)).isEqualTo("FAILED,attempt_count=2,failure_code=ATTEMPTS_EXHAUSTED");
        assertThat(state(normal)).startsWith("RUNNING,attempt_count=1");
    }

    @Test
    @DisplayName("X6-5: 단순 제외 구현(금지, attempt_count<MAX 조건으로 pick)은 정리 대상을 고르지 못해 QUEUED 로 남는다 — 정리 구현과의 대조")
    void simpleExclusionLeavesQueued() throws Exception {
        Observations log = new Observations("X6-5");
        UUID job = queuedAtMax(triggers(1).get(0));
        String exclusionPick = PICK.replace("where status = 'QUEUED'", "where status = 'QUEUED' and attempt_count < " + MAX);
        try (RawSession s = session("claim(단순 제외)", log)) {
            for (int poll = 1; poll <= 3; poll++) {
                assertThat(s.select("pick #" + poll + " (attempt_count < MAX 제외)", exclusionPick).rows()).isEmpty();
            }
            s.commit();
        }
        log.note("3회 poll 뒤 상태: " + state(job));
        assertThat(state(job)).as("금지된 구현의 결과: 영구 QUEUED").isEqualTo("QUEUED,attempt_count=2,failure_code=-");
    }

    @Test
    @DisplayName("X6-6: 혼합 테이블(종료 행 다수 + 정리 대상·정상 QUEUED 소수)에서 pick 계획이 부분 인덱스 ix_ai_reply_jobs_claim_queued 를 쓰는지 EXPLAIN 으로 기록한다")
    void explainPickUsesClaimIndex() {
        Observations log = new Observations("X6-6");
        jdbc.sql("""
                insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at)
                select gen_random_uuid(), :post, :human, :root, :root, 'x', 'ACTIVE', now() from generate_series(1, 4000)
                """).param("post", com.bantero.support.DbFixtures.POST_1).param("human", com.bantero.support.DbFixtures.HUMAN).param("root", aiRoot).update();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, created_at, updated_at)
                select gen_random_uuid(), :agent, c.id, 'SUCCEEDED', 1, now() - interval '1 day', now(), now()
                from (select id from comments where id <> :root and author_id = :human order by id limit 3990) c
                """).param("agent", AI).param("root", aiRoot).param("human", com.bantero.support.DbFixtures.HUMAN).update();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
                select gen_random_uuid(), :agent, c.id, 'QUEUED', case when rn <= 5 then 2 else 0 end, now() - make_interval(secs => rn),
                       case when rn <= 5 then null else current_date end, now(), now()
                from (select id, row_number() over (order by id desc) rn from comments where id <> :root and author_id = :human order by id desc limit 10) c
                """).param("agent", AI).param("root", aiRoot).param("human", com.bantero.support.DbFixtures.HUMAN).update();
        jdbc.sql("analyze ai_reply_jobs").update();
        String plan = String.join("\n", jdbc.sql("explain " + PICK).query(String.class).list());
        log.note("EXPLAIN:\n" + plan);
        long total = jdbc.sql("select count(*) from ai_reply_jobs").query(Long.class).single();
        long queued = jdbc.sql("select count(*) from ai_reply_jobs where status = 'QUEUED'").query(Long.class).single();
        log.note("행 수=%d, QUEUED=%d(그중 정리 대상 5)".formatted(total, queued));
        assertThat(plan).as("부분 인덱스 사용").contains("ix_ai_reply_jobs_claim_queued");
    }
}
