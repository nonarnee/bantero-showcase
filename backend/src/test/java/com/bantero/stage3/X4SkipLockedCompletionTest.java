package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.HeldTransaction.awaitBlocked;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.RawSession.Outcome;
import com.bantero.support.RawSession.Selected;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실험 X4(E6): 완료 트랜잭션이 fenced UPDATE(SUCCEEDED)를 하고 커밋하지 않은 동안, lease 만료 복구가 `for no key update skip locked` 로 후보를 고르면 그 행을 건너뛰는가.
 * (i) 완료 보류 중 (ii) 완료 커밋 뒤 (iii) 완료 롤백 뒤, 그리고 SKIP LOCKED 가 없을 때의 대기·재평가. 작업 행 하나, 2세션, READ COMMITTED 로 한정한다.
 */
class X4SkipLockedCompletionTest extends RExperimentBase {

    private static final String RECOVERY_PICK = """
            select id from ai_reply_jobs where status = 'RUNNING' and lease_until < now()
             order by lease_until for no key update skip locked limit 1
            """;
    private static final String RECOVERY_PICK_WAITING = """
            select id from ai_reply_jobs where status = 'RUNNING' and lease_until < now()
             order by lease_until for no key update limit 1
            """;

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private UUID job;

    @BeforeEach
    void seed() {
        UUID trigger = triggers(1).get(0);
        job = UUID.randomUUID();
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
        return jdbc.sql("select status || ',attempt_count=' || attempt_count || ',lease=' || (lease_until is not null) from ai_reply_jobs where id = :id")
                .param("id", job).query(String.class).single();
    }

    private Outcome complete(RawSession s) {
        return s.update("fenced 완료 SUCCEEDED(커밋 안 함)", RSql.DONE_SUCCEEDED, job, 1);
    }

    @Test
    @DisplayName("X4-1: 완료 UPDATE 보류 중 복구 pick(SKIP LOCKED)은 락 대기 없이 0행, 완료 커밋 뒤 다시 pick 해도 0행(SUCCEEDED)")
    void skipsRowBeingCompleted() throws Exception {
        Observations log = new Observations("X4-1");
        try (RawSession done = session("완료(W1)", log); RawSession recovery = session("복구 pick", log)) {
            assertThat(complete(done).rows()).isEqualTo(1);
            long start = System.nanoTime();
            Selected during = recovery.select("복구 pick (완료 보류 중, SKIP LOCKED)", RECOVERY_PICK);
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            log.note("복구 pick 소요 %dms(락 대기가 있었다면 완료가 끝날 때까지 블록됐을 것)".formatted(ms));
            assertThat(during.sqlState()).isNull();
            assertThat(during.rows()).as("건너뜀").isEmpty();
            recovery.rollback();
            done.commit();
            Selected after = recovery.select("복구 pick (완료 커밋 뒤)", RECOVERY_PICK);
            assertThat(after.rows()).isEmpty();
            recovery.commit();
        }
        log.note("최종 상태: " + state());
        assertThat(state()).startsWith("SUCCEEDED,");
    }

    @Test
    @DisplayName("X4-2: 완료가 롤백되면 이후 복구 pick 이 그 행을 고른다(건너뜀이 영구 제외가 아님)")
    void picksRowAfterCompletionRollback() throws Exception {
        Observations log = new Observations("X4-2");
        try (RawSession done = session("완료(W1)", log); RawSession recovery = session("복구 pick", log)) {
            assertThat(complete(done).rows()).isEqualTo(1);
            Selected during = recovery.select("복구 pick (완료 보류 중, SKIP LOCKED)", RECOVERY_PICK);
            assertThat(during.rows()).isEmpty();
            recovery.rollback();
            done.rollback();
            Selected after = recovery.select("복구 pick (완료 롤백 뒤)", RECOVERY_PICK);
            assertThat(after.rows()).as("롤백된 행은 다시 후보").hasSize(1);
            recovery.commit();
        }
        log.note("최종 상태: " + state());
        assertThat(state()).startsWith("RUNNING,");
    }

    @Test
    @DisplayName("X4-3(대조): SKIP LOCKED 없이 pick 하면 완료가 끝날 때까지 대기하고, 완료 커밋 뒤 WHERE 를 다시 평가해 0행이다")
    void waitingPickReevaluatesAfterCommit() throws Exception {
        Observations log = new Observations("X4-3");
        try (RawSession done = session("완료(W1)", log); RawSession recovery = session("복구 pick(대기형)", log)) {
            assertThat(complete(done).rows()).isEqualTo(1);
            Future<Selected> waiting = pool.submit(() -> recovery.select("복구 pick (SKIP LOCKED 없음)", RECOVERY_PICK_WAITING));
            awaitBlocked(jdbc, "for no key update limit 1");
            assertThat(waiting.isDone()).isFalse();
            log.note("복구 pick 이 락에서 대기 중임을 pg_stat_activity 로 확인");
            done.commit();
            Selected result = waiting.get(15, TimeUnit.SECONDS);
            assertThat(result.rows()).as("커밋 뒤 재평가로 후보에서 제외").isEmpty();
            recovery.commit();
        }
        log.note("최종 상태: " + state());
        assertThat(state()).startsWith("SUCCEEDED,");
    }
}
