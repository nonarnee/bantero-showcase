package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.HeldTransaction.awaitBlocked;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.RawSession.Outcome;
import com.bantero.support.Stage3CandidateDatabaseTest;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 실험 E2: 낡은 워커 W1(attempt 1)의 UPDATE 가 재점유한 W2(attempt 2)의 트랜잭션 때문에 대기한 뒤, 커밋 뒤 WHERE 를 다시 평가해 어떤 결과가 되는지.
 * 계약 stage3-api-db.md §3.1.5 의 fencing(`status='RUNNING' and attempt_count=:n`)이 성립하는지와, 완료만 fencing 하는 현재 계약 §4 의 상태(N1: Transient 미fencing,
 * claim 재시도 경로에 attempt_count 상한 없음)에서 한도 초과가 실제로 재현되는지를 확인한다. 독립 실험이며 운영 코드·계약을 바꾸지 않는다.
 * 결론은 "이 PostgreSQL 17.11 에서 이 문장 형태에 대해" 로 한정한다.
 */
class E2FencingInterleavingTest extends Stage3CandidateDatabaseTest {

    private static final int MAX_ATTEMPTS = 2;

    /** W2 의 복구 claim: lease 가 만료된 RUNNING 작업을 attempt+1 로 재점유한다. */
    private static final String RECOVERY_CLAIM = """
            update ai_reply_jobs set attempt_count = attempt_count + 1, lease_until = now() + interval '90 seconds', updated_at = now()
             where id = ? and status = 'RUNNING' and lease_until < now()
            """;
    /** 계약 §3.1.5 의 fencing 형태 완료. */
    private static final String FENCED_COMPLETE = """
            update ai_reply_jobs set status = 'SUCCEEDED', lease_until = null, updated_at = now()
             where id = ? and status = 'RUNNING' and attempt_count = ?
            """;
    /** 현재 계약 §4 의 Transient 갱신(fencing 없음, 상태만 확인). */
    private static final String UNFENCED_TRANSIENT = """
            update ai_reply_jobs set status = 'QUEUED', lease_until = null, next_attempt_at = now() + interval '10 seconds', updated_at = now()
             where id = ? and status = 'RUNNING'
            """;
    /** §3.1.5 제안의 fencing 형태 Transient 갱신. */
    private static final String FENCED_TRANSIENT = """
            update ai_reply_jobs set status = 'QUEUED', lease_until = null, next_attempt_at = now() + interval '10 seconds', updated_at = now()
             where id = ? and status = 'RUNNING' and attempt_count = ?
            """;
    /** 재시도 claim(#8). attempt_count 상한 검사가 없는 현재 계약 형태. */
    private static final String CLAIM_RETRY_NO_MAX = """
            update ai_reply_jobs set status = 'RUNNING', attempt_count = attempt_count + 1, lease_until = now() + interval '90 seconds', updated_at = now()
             where id = ? and status = 'QUEUED'
            """;
    /** N1 정정안: 재시도 claim 에 attempt_count < MAX 검사를 둔다. */
    private static final String CLAIM_RETRY_WITH_MAX = """
            update ai_reply_jobs set status = 'RUNNING', attempt_count = attempt_count + 1, lease_until = now() + interval '90 seconds', updated_at = now()
             where id = ? and status = 'QUEUED' and attempt_count < ?
            """;

    @Autowired DataSource dataSource;

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private UUID job;

    @BeforeEach
    void seed() {
        db.baseline();
        UUID root = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "나사 댓글", "ACTIVE", OffsetDateTime.now().minusMinutes(5), null, null);
        UUID trigger = db.comment(UUID.randomUUID(), POST_1, HUMAN, root, root, "사람 답글", "ACTIVE", OffsetDateTime.now().minusMinutes(4), null, null);
        job = UUID.randomUUID();
        // W1 이 attempt 1 로 점유했고 lease 가 이미 만료된 RUNNING 작업.
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, lease_until, next_attempt_at, created_at, updated_at)
                values (:id, :agent, :trigger, 'RUNNING', 1, now() - interval '1 minute', now(), now(), now())
                """).param("id", job).param("agent", AI).param("trigger", trigger).update();
    }

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    private String state() {
        return jdbc.sql("select 'status=' || status || ',attempt_count=' || attempt_count || ',lease=' || (lease_until is not null) from ai_reply_jobs where id = :id")
                .param("id", job).query(String.class).single();
    }

    /** W2 가 복구 claim 을 커밋하지 않은 채 두고, 낡은 W1 이 sqlB 를 실행해 대기하는 것을 확인한 뒤 W2 를 커밋한다. W1 의 결과를 돌려준다. */
    private Outcome staleWriterAfterRecoveryClaim(Observations log, String labelB, String sqlB, Object... paramsB) throws Exception {
        try (RawSession w2 = new RawSession("W2(복구 claim)", dataSource, log); RawSession w1 = new RawSession("W1(낡은 워커, attempt 1)", dataSource, log)) {
            Outcome claim = w2.update("복구 claim attempt 1→2", RECOVERY_CLAIM, job);
            assertThat(claim.rows()).as("복구 claim 영향 행").isEqualTo(1);
            Future<Outcome> stale = pool.submit(() -> w1.update(labelB, sqlB, paramsB));
            awaitBlocked(jdbc, "update ai_reply_jobs");
            assertThat(stale.isDone()).as("낡은 워커의 UPDATE 는 재점유 트랜잭션의 행 락을 기다린다").isFalse();
            log.note("W1 이 락에서 대기 중임을 pg_stat_activity 로 확인(wait_event_type=Lock)");
            w2.commit();
            Outcome result = stale.get(15, TimeUnit.SECONDS);
            w1.commit();
            log.note("최종 상태: " + state());
            return result;
        }
    }

    @Test
    @DisplayName("E2-1: fencing 형태 완료(status='RUNNING' and attempt_count=1) — 재점유 커밋 뒤 낡은 워커의 완료는 0행이다")
    void e2_1_fencedCompleteGetsZeroRows() throws Exception {
        Observations log = new Observations("E2-1");
        log.note("초기 상태: " + state());
        Outcome w1 = staleWriterAfterRecoveryClaim(log, "fenced 완료(attempt=1)", FENCED_COMPLETE, job, 1);
        assertThat(w1.failed()).isFalse();
        assertThat(w1.rows()).isEqualTo(0);
        assertThat(state()).isEqualTo("status=RUNNING,attempt_count=2,lease=true");
    }

    @Test
    @DisplayName("E2-2 (N1 재현): fencing 없는 Transient 갱신은 재점유 뒤에도 1행 갱신해 작업을 QUEUED(attempt 2)로 되돌리고, 상한 없는 재시도 claim 이 attempt 3 으로 올린다")
    void e2_2_unfencedTransientReproducesN1() throws Exception {
        Observations log = new Observations("E2-2");
        log.note("초기 상태: " + state());
        Outcome w1 = staleWriterAfterRecoveryClaim(log, "미fenced Transient(status 만 확인)", UNFENCED_TRANSIENT, job);
        assertThat(w1.failed()).as("SQLState=%s %s", w1.sqlState(), w1.message()).isFalse();
        assertThat(w1.rows()).as("낡은 워커가 W2 의 점유를 덮어쓴다").isEqualTo(1);
        assertThat(state()).isEqualTo("status=QUEUED,attempt_count=2,lease=false");
        // 이어서 claim 의 재시도 경로(attempt_count 상한 검사 없음)
        try (RawSession claimer = new RawSession("claim(재시도 경로, 상한 없음)", dataSource, log)) {
            Outcome next = claimer.update("재시도 claim(상한 없음)", CLAIM_RETRY_NO_MAX, job);
            claimer.commit();
            assertThat(next.rows()).isEqualTo(1);
        }
        log.note("최종 상태: " + state() + " (한도 MAX=" + MAX_ATTEMPTS + ")");
        Integer attempts = jdbc.sql("select attempt_count from ai_reply_jobs where id = :id").param("id", job).query(Integer.class).single();
        assertThat(attempts).as("시도 한도(MAX=2)를 넘겼다 — 슬롯 3개").isEqualTo(3).isGreaterThan(MAX_ATTEMPTS);
    }

    @Test
    @DisplayName("E2-3: fencing 형태 Transient 갱신(attempt_count=1) — 재점유 커밋 뒤 낡은 워커의 Transient 는 0행이고 작업은 W2 의 RUNNING(attempt 2)으로 남는다")
    void e2_3_fencedTransientGetsZeroRows() throws Exception {
        Observations log = new Observations("E2-3");
        log.note("초기 상태: " + state());
        Outcome w1 = staleWriterAfterRecoveryClaim(log, "fenced Transient(attempt=1)", FENCED_TRANSIENT, job, 1);
        assertThat(w1.failed()).isFalse();
        assertThat(w1.rows()).isEqualTo(0);
        assertThat(state()).isEqualTo("status=RUNNING,attempt_count=2,lease=true");
    }

    @Test
    @DisplayName("E2-4 (N1 정정안 단독의 효과): QUEUED(attempt 2) 상태에서 attempt_count < MAX 검사가 있는 재시도 claim 은 0행이다 — 단 작업은 QUEUED 로 남는다(정리 규칙 필요)")
    void e2_4_maxCheckAloneLeavesStuckQueued() throws Exception {
        Observations log = new Observations("E2-4");
        log.note("초기 상태: " + state());
        staleWriterAfterRecoveryClaim(log, "미fenced Transient(status 만 확인)", UNFENCED_TRANSIENT, job);
        assertThat(state()).isEqualTo("status=QUEUED,attempt_count=2,lease=false");
        try (RawSession claimer = new RawSession("claim(재시도 경로, 상한 있음)", dataSource, log)) {
            Outcome next = claimer.update("재시도 claim(attempt_count < " + MAX_ATTEMPTS + ")", CLAIM_RETRY_WITH_MAX, job, MAX_ATTEMPTS);
            claimer.commit();
            assertThat(next.failed()).isFalse();
            assertThat(next.rows()).as("상한 검사가 claim 을 막는다").isEqualTo(0);
        }
        log.note("최종 상태: " + state());
        assertThat(state()).as("상한 검사만으로는 작업이 영원히 QUEUED 로 남는다: fencing(2)이 이 상태에 도달하지 못하게 해야 한다")
                .isEqualTo("status=QUEUED,attempt_count=2,lease=false");
    }

    @Test
    @DisplayName("E2-5 (대조): 재점유 트랜잭션이 이미 커밋된 뒤에 시작한 낡은 워커의 fencing 완료도 대기 없이 0행이다")
    void e2_5_fencedCompleteAfterCommittedRecovery() throws Exception {
        Observations log = new Observations("E2-5");
        log.note("초기 상태: " + state());
        try (RawSession w2 = new RawSession("W2(복구 claim)", dataSource, log); RawSession w1 = new RawSession("W1(낡은 워커, attempt 1)", dataSource, log)) {
            assertThat(w2.update("복구 claim attempt 1→2", RECOVERY_CLAIM, job).rows()).isEqualTo(1);
            w2.commit();
            Outcome stale = w1.update("fenced 완료(attempt=1)", FENCED_COMPLETE, job, 1);
            w1.commit();
            assertThat(stale.rows()).isEqualTo(0);
        }
        log.note("최종 상태: " + state());
        assertThat(state()).isEqualTo("status=RUNNING,attempt_count=2,lease=true");
    }
}
