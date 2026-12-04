package com.bantero.ai;

import static com.bantero.support.DbFixtures.HUMAN;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.comment.CommentDeleteService;
import com.bantero.support.HeldTransaction;
import com.bantero.support.PausePoints;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * ADR 0008 최종 승인 전 추가 검증 A: 시도 한도(2)에 이른 만료 RUNNING 작업의 복구 종결 {@code FAILED(LEASE_EXPIRED)} 와 낡은 워커(attempt 2)의 늦은 완료·Transient·Skip·Permanent 의 서비스 수준 경합.
 * 순차 시험은 {@code AiWorkerClaimTest} #13·#14 와 {@code AiWorkerCompletionTest} RT-57 이 있고, 여기는 행 락 대기를 정지점({@link PausePoints})으로 통제한 동시 경합이다.
 * 운영 {@link AiJobClaimer}·{@link AiJobCompleter} 와 실제 PostgreSQL 을 쓰고 의도한 인터리빙은 pg_stat_activity 의 락 대기로 확인한다. 단일 실행 관찰이며 교착 부재의 증명이 아니다.
 * A4(만료 복구와 트리거 삭제의 경합)는 아래 A4-a~d 다. 기대 결과는 계약(삭제된 트리거의 작업은 복구에서 CANCELLED 를 우선하되 트리거는 락 없이 읽는 P1 최선 노력,
 * r-p1 문서 §복구·취소와 X5)과 {@code AiJobClaimer.recover} 의 실제 트랜잭션 순서(트리거 읽기 → 시도 한도 검사 → 종결 UPDATE)를 대조해 정했다: 복구가 DELETED 를 읽으면 CANCELLED,
 * ACTIVE 를 읽은 뒤 삭제가 커밋되면 최선 노력 범위에서 LEASE_EXPIRED(또는 소비 후 취소)가 가능하다. 계약 표 #14 에는 {@code [결정 필요]} 가 남아 있고 이 시험은 그것을 확정하지 않는다
 * (현재 동작을 고정하는 시험이며 우선순위를 강화하는 방향으로 바뀌면 갱신한다). 여기서 "N1"이라 부르지 않는다: 계약의 N1 은 attempt_count&lt;MAX 검사 누락이고,
 * RT-44 의 N1 은 claim 이 트리거를 락 없이 읽은 뒤 삭제가 커밋되는 틈의 시험 라벨(AiWorkerInterleavingTest)이다.
 * attempt_count 조건 제거 변이는 이 클래스가 아니라 기존 시험(E2·N3-a 등)이 책임지고, 여기서는 attempt 가 오르지 않는 종결을 막는 status='RUNNING' 조건만 검증한다.
 */
class AiWorkerLeaseExpiredRaceTest extends AiConcurrencyTestBase {

    @org.springframework.beans.factory.annotation.Autowired CommentDeleteService deleteService;

    private static final String RECOVERY_CLOSE = "lease_until = null, reserved_budget_date = null"; // closeClaimed 의 UPDATE 문장(복구 종결·취소)

    /** attempt 2(= 시도 한도) 로 RUNNING 이던 작업의 lease 가 만료된 상태. 반환값은 낡은 워커(attempt 2)의 claim 결과다. */
    private ClaimResult.Claimed expiredAtMaxAttempts() {
        ClaimResult.Claimed first = claimOne(); // attempt 1
        assertThat(completer.transientFailure(first, completer.newDeadline())).isEqualTo(CompletionOutcome.APPLIED_TERMINAL); // QUEUED + backoff 30초
        clock.set(T0.plusSeconds(40));
        ClaimResult.Claimed stale = claimOne(); // attempt 2
        assertThat(stale.attempt()).isEqualTo(2);
        clock.set(T0.plusSeconds(40 + 200)); // lease(90초) 만료
        assertThat(budget(day(T0))).as("정산: 소비 2, 예약 0").containsExactly(0, 2);
        return stale;
    }

    private void assertClosedByRecovery(Trigger t) {
        Map<String, Object> row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo("LEASE_EXPIRED");
        assertThat(((Number) row.get("attempt_count")).intValue()).as("attempt 는 그대로").isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertThat(budget(day(T0))).as("복구 종결은 예산을 건드리지 않는다").containsExactly(0, 2);
    }

    @Test
    @DisplayName("A1: 복구 claim 이 FAILED(LEASE_EXPIRED) UPDATE 뒤 정지점에서 작업 행 락을 쥔 동안 낡은 Reply 완료가 도착하면 기다렸다가, 복구 커밋 뒤 LOST_TO_RECOVERY 다(댓글 0, 예산 불변)")
    void staleReplyCompletionLosesToLeaseExpiredClose() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed stale = expiredAtMaxAttempts();
        Future<ClaimResult> recovery;
        Future<CompletionOutcome> late;
        try (var gate = PausePoints.hold(dataSource, PausePoints.jobKey(t.jobId()))) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, RECOVERY_CLOSE); // 복구 종결 UPDATE 뒤 정지점에서 행 락을 쥔 채 멈춤
            late = pool.submit(() -> complete(stale));
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast"); // 낡은 완료가 트리거 FOR SHARE 를 지나 작업 UPDATE 에서 기다린다
            assertThat(late.isDone()).isFalse();
            gate.open();
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(new ClaimResult.Cleaned(t.jobId()));
        assertThat(late.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.LOST_TO_RECOVERY);
        assertClosedByRecovery(t);
        assertAudit("A1");
    }

    @Test
    @DisplayName("A2: 낡은 Reply 완료가 작업 행을 쥐고 멈춘 동안 복구 claim 은 기다리지 않고 건너뛰고(Empty), 완료가 커밋된 뒤에도 SUCCEEDED 를 FAILED(LEASE_EXPIRED) 로 덮지 않는다")
    void recoveryClaimSkipsRowHeldByLateCompletionAndDoesNotOverwriteSuccess() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed stale = expiredAtMaxAttempts();
        Future<CompletionOutcome> late;
        try (var gate = PausePoints.hold(dataSource, PausePoints.jobKey(t.jobId()))) {
            late = pool.submit(() -> complete(stale));
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast"); // 완료의 작업 UPDATE 뒤 정지점에서 행 락을 쥔 채 멈춤
            long t0 = System.nanoTime();
            assertThat(pool.submit(claimer::claim).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("SKIP LOCKED: 기다리지 않고 건너뜀").isInstanceOf(ClaimResult.Empty.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isLessThan(5_000);
            gate.open();
        }
        assertThat(late.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.APPLIED);
        assertThat(claimer.claim()).as("SUCCEEDED 는 복구 대상이 아니다").isInstanceOf(ClaimResult.Empty.class);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(attempt(t.jobId())).isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertThat(budget(day(T0))).containsExactly(0, 2);
        assertAudit("A2");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"transient", "skip", "permanent"})
    @DisplayName("A3: 복구 claim 이 FAILED(LEASE_EXPIRED) 를 쥔 채 멈춘 동안 도착한 낡은 Transient·Skip·Permanent 는 복구 커밋 뒤 FENCED_NOOP 이다 — LEASE_EXPIRED 종결을 QUEUED·SKIPPED·다른 FAILED 로 덮지 않는다")
    void staleNonReplyTransitionsAreFencedByLeaseExpiredClose(String variant) throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed stale = expiredAtMaxAttempts();
        Future<ClaimResult> recovery;
        Future<CompletionOutcome> late;
        try (var gate = PausePoints.hold(dataSource, PausePoints.jobKey(t.jobId()))) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, RECOVERY_CLOSE);
            late = switch (variant) {
                case "transient" -> pool.submit(() -> completer.transientFailure(stale, completer.newDeadline()));
                case "skip" -> pool.submit(() -> completer.finish(stale, "SKIPPED", null, completer.newDeadline()));
                default -> pool.submit(() -> completer.finish(stale, "FAILED", "PERMANENT_ERROR", completer.newDeadline()));
            };
            HeldTransaction.awaitBlocked(jdbc, "update ai_reply_jobs", 2); // 복구(정지점 대기)와 낡은 전이(행 락 대기)가 모두 기다린다
            assertThat(late.isDone()).as(variant).isFalse();
            gate.open();
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(new ClaimResult.Cleaned(t.jobId()));
        assertThat(late.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as(variant).isEqualTo(CompletionOutcome.FENCED_NOOP);
        assertClosedByRecovery(t);
        assertAudit("A3 " + variant);
    }

    // ---- A4: 만료 복구 ↔ 트리거 삭제 ----

    private long deletedTriggers(Trigger t) {
        return count("select count(*) from comments where id = '" + t.commentId() + "' and status = 'DELETED'");
    }

    @Test
    @DisplayName("A4-a: 삭제가 먼저 커밋되면 복구는 DELETED 를 관찰해 CANCELLED 를 우선한다(시도 한도에 이른 작업이라도 LEASE_EXPIRED 가 아니다) — failure_code 없음, attempt 2, 댓글 0, 예산 불변")
    void deleteCommittedBeforeRecoveryCancelsInsteadOfLeaseExpired() throws Exception {
        Trigger t = trigger();
        expiredAtMaxAttempts();
        pool.submit(() -> deleteService.delete(HUMAN, t.commentId())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(deletedTriggers(t)).isEqualTo(1);
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cancelled(t.jobId()));
        Map<String, Object> row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("CANCELLED");
        assertThat(row.get("failure_code")).isNull();
        assertThat(((Number) row.get("attempt_count")).intValue()).isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertThat(budget(day(T0))).containsExactly(0, 2);
        assertAudit("A4-a");
    }

    @Test
    @DisplayName("A4-b: 복구가 트리거를 ACTIVE 로 읽고 LEASE_EXPIRED 로 종결 UPDATE 한 뒤 정지점에서 멈춘 동안 삭제가 커밋되면(삭제는 작업 행을 기다리지 않는다) 복구는 FAILED(LEASE_EXPIRED) 로 커밋된다 — P1 최선 노력, 현재 동작을 고정")
    void deleteCommittedAfterRecoveryReadsActiveStillClosesAsLeaseExpired() throws Exception {
        Trigger t = trigger();
        expiredAtMaxAttempts();
        Future<ClaimResult> recovery;
        try (var gate = PausePoints.hold(dataSource, PausePoints.jobKey(t.jobId()))) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, RECOVERY_CLOSE); // 트리거 읽기(ACTIVE)와 종결 UPDATE 가 끝나고 정지점에서 행 락을 쥔 채 멈춤
            pool.submit(() -> deleteService.delete(HUMAN, t.commentId())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS); // 댓글 행 UPDATE 라 작업 행 락과 충돌하지 않는다
            assertThat(deletedTriggers(t)).as("삭제는 복구가 끝나기 전에 커밋됐다").isEqualTo(1);
            assertThat(recovery.isDone()).isFalse();
            gate.open();
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(new ClaimResult.Cleaned(t.jobId()));
        assertClosedByRecovery(t);
        assertThat(deletedTriggers(t)).isEqualTo(1);
        assertAudit("A4-b");
    }

    @Test
    @DisplayName("A4-c: 만료 종결 FAILED(LEASE_EXPIRED) 가 이미 커밋된 뒤의 삭제는 작업을 사후에 CANCELLED 로 바꾸지 않는다 — 행 불변, 다시 선택되지 않음")
    void deleteAfterLeaseExpiredCloseDoesNotChangeJob() throws Exception {
        Trigger t = trigger();
        expiredAtMaxAttempts();
        assertThat(claimer.claim()).isEqualTo(new ClaimResult.Cleaned(t.jobId()));
        Map<String, Object> before = job(t.jobId());
        pool.submit(() -> deleteService.delete(HUMAN, t.commentId())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(deletedTriggers(t)).isEqualTo(1);
        assertThat(job(t.jobId())).as("삭제가 종결된 작업 행을 건드리지 않는다").isEqualTo(before);
        assertThat(claimer.claim()).isInstanceOf(ClaimResult.Empty.class);
        assertClosedByRecovery(t);
        assertAudit("A4-c");
    }

    @Test
    @DisplayName("A4-d: 시도 한도 미만의 복구가 ACTIVE 를 읽고 예산 행에서 기다리는 동안 삭제가 커밋되면 복구는 attempt 2 로 RUNNING(소비 1칸)이 되고, 완료가 DELETED 를 보고 CANCELLED 로 닫는다 — 소비된 호출을 소급 취소하지 않는다(P1)")
    void deleteBetweenRecoveryReadAndConsumeLetsRecoveryClaimThenCancelsAtCompletion() throws Exception {
        Trigger t = trigger();
        claimOne(); // attempt 1 (< MAX 2)
        clock.set(T0.plusSeconds(200)); // lease 만료
        assertThat(budget(day(T0))).containsExactly(0, 1);
        Future<ClaimResult> recovery;
        try (HeldTransaction budgetLock = holdBudget(day(T0))) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets"); // 작업 행 락을 쥐고 트리거를 ACTIVE 로 읽은 뒤 예산 (d) 에서 기다린다
            pool.submit(() -> deleteService.delete(HUMAN, t.commentId())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(deletedTriggers(t)).isEqualTo(1);
            assertThat(recovery.isDone()).isFalse();
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        ClaimResult.Claimed claimed = (ClaimResult.Claimed) recovery.get();
        assertThat(claimed.attempt()).isEqualTo(2);
        assertThat(budget(day(T0))).as("복구가 소비 1칸").containsExactly(0, 2);
        assertThat(complete(claimed)).isEqualTo(CompletionOutcome.APPLIED_CANCELLED);
        Map<String, Object> row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("CANCELLED");
        assertThat(((Number) row.get("attempt_count")).intValue()).isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertThat(budget(day(T0))).as("취소돼도 소비한 슬롯은 돌려주지 않는다").containsExactly(0, 2);
        assertAudit("A4-d");
    }
}
