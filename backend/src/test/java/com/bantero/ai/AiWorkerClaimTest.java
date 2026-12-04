package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HeldTransaction;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * claim·정산 R·lease 복구·B1 정리(정산표 #4~#14, RT-42·43·45·55·58·59). 한도 L=30(기본), 시도 한도 MAX=2.
 * 로컬 단일 실행의 관찰이며 동시성 안전성 증명이 아니다.
 */
class AiWorkerClaimTest extends AiWorkerTestBase {

    private void seedBudget(java.time.LocalDate d, int reserved, int consumed, int limit) {
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values (:d, :r, :c, :l)")
                .param("d", d).param("r", reserved).param("c", consumed).param("l", limit).update();
    }

    @Test
    @DisplayName("#4: 같은 날 claim — RUNNING, attempt 1, lease = now+90s, 예약 NULL, 예산 reserved −1 / consumed +1")
    void claimSameDay() throws Exception {
        Trigger t = trigger();
        assertThat(budget(day(T0))).containsExactly(1, 0);
        ClaimResult.Claimed c = claimOne();
        assertThat(c.jobId()).isEqualTo(t.jobId());
        assertThat(c.attempt()).isEqualTo(1);
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("RUNNING");
        assertThat(row.get("reserved_budget_date")).isNull();
        assertThat(instant(row.get("lease_until"))).isEqualTo(T0.plusSeconds(90));
        assertThat(budget(day(T0))).containsExactly(0, 1);
    }

    @Test
    @DisplayName("#5: 날짜가 바뀐 뒤 claim — D 를 해제하고 E 에서 한 칸 소비한다(자정 횡단)")
    void claimAfterMidnight() throws Exception {
        clock.set(java.time.Instant.parse("2026-11-01T23:59:59Z"));
        Trigger t = trigger();
        clock.set(java.time.Instant.parse("2026-11-02T00:00:01Z"));
        claimOne();
        assertThat(budget(java.time.LocalDate.of(2026, 11, 1))).as("D 해제").containsExactly(0, 0);
        assertThat(budget(java.time.LocalDate.of(2026, 11, 2))).as("E 소비").containsExactly(0, 1);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("#6: 날짜가 바뀌었고 E 가 한도에 도달 — FAILED(BUDGET_LIMIT), D 만 해제, E 는 변하지 않는다")
    void claimAfterMidnightLimitReached() throws Exception {
        clock.set(java.time.Instant.parse("2026-11-01T23:59:59Z"));
        Trigger t = trigger();
        clock.set(java.time.Instant.parse("2026-11-02T00:00:01Z"));
        seedBudget(java.time.LocalDate.of(2026, 11, 2), 0, 30, 30);
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.BudgetLimited(t.jobId()));
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo("BUDGET_LIMIT");
        assertThat(row.get("reserved_budget_date")).isNull();
        assertThat(budget(java.time.LocalDate.of(2026, 11, 1))).containsExactly(0, 0);
        assertThat(budget(java.time.LocalDate.of(2026, 11, 2))).containsExactly(0, 30);
    }

    @Test
    @DisplayName("#7: 호출 전 취소 — 트리거가 삭제돼 있으면 CANCELLED 이고 예약이 해제된다(소비 없음)")
    void cancelBeforeCall() throws Exception {
        Trigger t = trigger();
        deleteComment(t.commentId());
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cancelled(t.jobId()));
        assertThat(status(t.jobId())).isEqualTo("CANCELLED");
        assertThat(job(t.jobId()).get("reserved_budget_date")).isNull();
        assertThat(budget(day(T0))).containsExactly(0, 0);
    }

    private UUID seedQueuedRetry(UUID triggerComment, int attempt) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, created_at, updated_at)
                values (:id, :agent, :t, 'QUEUED', :a, :now, :now, :now)
                """).param("id", id).param("agent", com.bantero.support.DbFixtures.AI).param("t", triggerComment).param("a", attempt)
                .param("now", OffsetDateTime.ofInstant(T0, java.time.ZoneOffset.UTC)).update();
        return id;
    }

    private UUID bareTrigger() {
        return comment(com.bantero.support.DbFixtures.HUMAN, nasaRoot, nasaRoot, "직접 시딩한 트리거");
    }

    @Test
    @DisplayName("#8: 재시도 claim(attempt 1 → 2) — 예약 없이 소비 한 칸")
    void retryClaim() {
        UUID job = seedQueuedRetry(bareTrigger(), 1);
        ClaimResult.Claimed c = claimOne();
        assertThat(c.jobId()).isEqualTo(job);
        assertThat(c.attempt()).isEqualTo(2);
        assertThat(budget(day(T0))).containsExactly(0, 1);
    }

    @Test
    @DisplayName("#9: 재시도 claim 에서 한도 도달 — FAILED(BUDGET_LIMIT), 예산 변화 없음")
    void retryClaimLimitReached() {
        UUID job = seedQueuedRetry(bareTrigger(), 1);
        seedBudget(day(T0), 0, 30, 30);
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.BudgetLimited(job));
        assertThat(job(job).get("failure_code")).isEqualTo("BUDGET_LIMIT");
        assertThat(budget(day(T0))).containsExactly(0, 30);
    }

    @Test
    @DisplayName("#10: 재시도 claim 에서 트리거가 삭제됨 — CANCELLED, 예산 변화 없음")
    void retryClaimTriggerDeleted() {
        UUID trig = bareTrigger();
        UUID job = seedQueuedRetry(trig, 1);
        deleteComment(trig);
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cancelled(job));
        assertThat(status(job)).isEqualTo("CANCELLED");
        assertThat(budget(day(T0))).containsExactly(0, 0);
    }

    @Test
    @DisplayName("아직 때가 안 된 QUEUED 와 lease 가 남은 RUNNING 은 claim 되지 않는다")
    void notDueIsNotClaimed() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :n where id = :id").param("id", t.jobId()).param("n", OffsetDateTime.ofInstant(T0.plusSeconds(60), java.time.ZoneOffset.UTC)).update();
        assertThat(claimer.claim()).isInstanceOf(ClaimResult.Empty.class);
        clock.set(T0.plusSeconds(60));
        claimOne();
        clock.set(T0.plusSeconds(60 + 89));
        assertThat(claimer.claim()).as("lease 90초가 지나기 전").isInstanceOf(ClaimResult.Empty.class);
    }

    @Test
    @DisplayName("RT-45 / #11: lease 만료 복구 — attempt+1, 새 lease, 새 슬롯 1칸 소비")
    void leaseRecovery() throws Exception {
        Trigger t = trigger();
        claimOne();
        clock.set(T0.plusSeconds(91));
        ClaimResult.Claimed again = claimOne();
        assertThat(again.attempt()).isEqualTo(2);
        assertThat(instant(job(t.jobId()).get("lease_until"))).isEqualTo(T0.plusSeconds(91 + 90));
        assertThat(budget(day(T0))).containsExactly(0, 2);
    }

    @Test
    @DisplayName("#12: 복구 중 한도 도달 — FAILED(BUDGET_LIMIT)")
    void recoveryLimitReached() throws Exception {
        Trigger t = trigger();
        claimOne();
        clock.set(T0.plusSeconds(91));
        jdbc.sql("update ai_daily_budgets set consumed_calls = 30 where budget_date_utc = :d").param("d", day(T0)).update();
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.BudgetLimited(t.jobId()));
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("BUDGET_LIMIT");
    }

    @Test
    @DisplayName("#13: 시도 한도에 이른 만료 작업 — FAILED(LEASE_EXPIRED), attempt 유지, 예산 변화 없음")
    void recoveryAtMaxAttempts() throws Exception {
        Trigger t = trigger();
        claimOne();
        clock.set(T0.plusSeconds(91));
        claimOne(); // attempt 2 = MAX
        clock.set(T0.plusSeconds(200));
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cleaned(t.jobId()));
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo("LEASE_EXPIRED");
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(row.get("lease_until")).isNull();
        assertThat(budget(day(T0))).containsExactly(0, 2);
    }

    @Test
    @DisplayName("#14(P1): 만료된 작업의 트리거가 삭제됨 — 시도 한도에 이르렀어도 CANCELLED 가 LEASE_EXPIRED 보다 우선한다")
    void recoveryCancelWinsOverExhausted() throws Exception {
        Trigger t = trigger();
        claimOne();
        clock.set(T0.plusSeconds(91));
        claimOne();
        clock.set(T0.plusSeconds(200));
        deleteComment(t.commentId());
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cancelled(t.jobId()));
        assertThat(status(t.jobId())).isEqualTo("CANCELLED");
        assertThat(budget(day(T0))).containsExactly(0, 2);
    }

    @Test
    @DisplayName("F4 리셋: claim 성공은 claim_failure_count 를 0 으로 되돌린다")
    void claimResetsClaimFailureCount() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 2 where id = :id").param("id", t.jobId()).update();
        claimOne();
        assertThat(job(t.jobId()).get("claim_failure_count")).isEqualTo(0);
    }

    @Test
    @DisplayName("RT-55·58 (N1): QUEUED 이고 attempt = MAX 인 작업은 claim 이 RUNNING 으로 올리지 않고 FAILED(ATTEMPTS_EXHAUSTED)로 정리한다")
    void exhaustedQueuedIsCleanedNotClaimed() {
        UUID job = seedQueuedRetry(bareTrigger(), 2);
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cleaned(job));
        var row = job(job);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertThat(row.get("attempt_count")).as("RUNNING 이 된 적 없고 attempt 는 그대로").isEqualTo(2);
        assertThat(budget(day(T0))).as("정리는 예산을 건드리지 않는다").containsExactly(0, 0);
        assertThat(count("select count(*) from ai_reply_jobs where status = 'QUEUED' and attempt_count >= 2")).isZero();
    }

    @Test
    @DisplayName("RT-59: 정리 대상이 앞에 여럿 있어도 한 번의 runOnce 가 모두 정리하고 뒤의 정상 작업을 처리한다")
    void runOnceCleansThenProcessesNormalJob() throws Exception {
        List<UUID> exhausted = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            UUID id = seedQueuedRetry(bareTrigger(), 2);
            jdbc.sql("update ai_reply_jobs set next_attempt_at = :n where id = :id").param("id", id).param("n", OffsetDateTime.ofInstant(T0.minusSeconds(100 - i), java.time.ZoneOffset.UTC)).update();
            exhausted.add(id);
        }
        Trigger normal = trigger();
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        for (UUID id : exhausted) {
            assertThat(job(id).get("failure_code")).isEqualTo("ATTEMPTS_EXHAUSTED");
        }
        assertThat(status(normal.jobId())).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("RT-42: 8 스레드가 5개 작업을 동시에 claim — 각 작업은 정확히 한 번, attempt 1")
    void concurrentClaimIsExactlyOnce() throws Exception {
        List<UUID> jobs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            jobs.add(trigger().jobId());
        }
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<List<ClaimResult.Claimed>>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    List<ClaimResult.Claimed> mine = new ArrayList<>();
                    while (claimer.claim() instanceof ClaimResult.Claimed c) {
                        mine.add(c);
                    }
                    return mine;
                }));
            }
            List<ClaimResult.Claimed> all = new ArrayList<>();
            for (var f : futures) {
                all.addAll(f.get(60, TimeUnit.SECONDS));
            }
            assertThat(all).extracting(ClaimResult.Claimed::jobId).containsExactlyInAnyOrderElementsOf(jobs);
            assertThat(all).allMatch(c -> c.attempt() == 1);
            assertThat(budget(day(T0))).containsExactly(0, 5);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("RT-42: 다른 트랜잭션이 행 락을 쥔 작업은 대기 없이 건너뛴다(SKIP LOCKED)")
    void lockedRowIsSkippedWithoutWaiting() throws Exception {
        Trigger t = trigger();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (HeldTransaction held = new HeldTransaction(transactionManager, pool,
                () -> jdbc.sql("select id from ai_reply_jobs where id = :id for no key update").param("id", t.jobId()).query(UUID.class).single())) {
            long start = System.nanoTime();
            ClaimResult r = claimer.claim();
            assertThat(r).isInstanceOf(ClaimResult.Empty.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("대기하지 않음").isLessThan(Duration.ofSeconds(3));
        } finally {
            pool.shutdownNow();
        }
        claimOne();
    }
}
