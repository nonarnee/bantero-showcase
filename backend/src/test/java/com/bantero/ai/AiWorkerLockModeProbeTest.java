package com.bantero.ai;

import static com.bantero.support.HeldTransaction.GRANTED;
import static com.bantero.support.HeldTransaction.LOCK_NOT_AVAILABLE;
import static com.bantero.support.HeldTransaction.probe;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HeldTransaction;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * RT-49: 운영 트랜잭션(claim·완료·등록·기록/종결)이 진행 중일 때 쥐고 있는 행 락의 모드를 다른 연결의 {@code FOR <모드> NOWAIT} 탐침으로 확인한다(계약 §3.1.7 표).
 * 행 락은 pg_locks 로 보이지 않으므로 탐침 조합으로 가른다: KEY SHARE 가 통과하면 FOR UPDATE 가 아니다, SHARE 가 충돌하면 NO KEY UPDATE 이상이다 등.
 * 서비스 트랜잭션은 "다음 문장이 막히는 지점"까지의 락만 관찰할 수 있어 그 지점을 외부 트랜잭션으로 만든다. 모드 확인이며 교착 부재의 증명이 아니다.
 * 삭제 경로(댓글 행 NO KEY UPDATE)는 {@code D4LockModeTest}(RT-38)가 확인한다.
 */
class AiWorkerLockModeProbeTest extends AiConcurrencyTestBase {

    @Autowired AiWorkerRepository repo;
    @Autowired ClaimFailureGuard failureGuard;

    private LocalDate today() {
        return day(T0);
    }

    private String probeJob(UUID jobId, String mode) throws Exception {
        return probe(dataSource, "ai_reply_jobs", jobId, mode);
    }

    private String probeComment(UUID commentId, String mode) throws Exception {
        return probe(dataSource, "comments", commentId, mode);
    }

    @Test
    @DisplayName("claim: 작업 행에 FOR NO KEY UPDATE — KEY SHARE 탐침은 통과(FOR UPDATE 가 아니다), SHARE·NO KEY UPDATE·UPDATE 는 충돌. 트리거 댓글 행은 락을 쥐지 않는다(UPDATE 탐침도 통과)")
    void claimHoldsJobRowForNoKeyUpdateAndNoCommentLock() throws Exception {
        Trigger t = trigger();
        Future<ClaimResult> claim;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            claim = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets"); // 작업 행 락을 쥐고 예산 UPDATE 에서 기다린다
            assertThat(probeJob(t.jobId(), "key share")).as("claim 이 FOR UPDATE 로 격상되면 여기서 충돌한다").isEqualTo(GRANTED);
            assertThat(probeJob(t.jobId(), "share")).isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probeJob(t.jobId(), "no key update")).isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probeJob(t.jobId(), "update")).isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probeComment(t.commentId(), "update")).as("트리거 댓글은 락 없이 읽는다").isEqualTo(GRANTED);
        }
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertAudit("RT-49 claim");
    }

    @Test
    @DisplayName("lease 복구 claim: 만료된 RUNNING 작업 행도 FOR NO KEY UPDATE — KEY SHARE 탐침은 통과, SHARE·UPDATE 는 충돌(QUEUED pick 과 별도 질의라 따로 확인)")
    void recoveryClaimHoldsExpiredRunningJobRowForNoKeyUpdate() throws Exception {
        Trigger t = trigger();
        claimOne(); // RUNNING attempt 1
        clock.set(T0.plusSeconds(200)); // lease 만료
        Future<ClaimResult> recovery;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets"); // 복구가 작업 행 락을 쥐고 예산 (d) 에서 기다린다
            assertThat(probeJob(t.jobId(), "key share")).as("복구 pick 이 FOR UPDATE 로 격상되면 여기서 충돌한다").isEqualTo(GRANTED);
            assertThat(probeJob(t.jobId(), "share")).isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probeJob(t.jobId(), "update")).isEqualTo(LOCK_NOT_AVAILABLE);
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertAudit("RT-49 복구 claim");
    }

    @Test
    @DisplayName("완료(Reply): 트리거 댓글 행에 FOR SHARE — KEY SHARE·SHARE 탐침은 통과, NO KEY UPDATE·UPDATE 는 충돌(삭제와 직렬화되는 근거)")
    void completionHoldsTriggerCommentForShare() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed claimed = claimOne();
        Future<CompletionOutcome> completion;
        try (HeldTransaction jobLock = holdJob(t.jobId())) {
            completion = pool.submit(() -> complete(claimed));
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast"); // 트리거 FOR SHARE 를 쥐고 작업 UPDATE 에서 기다린다
            assertThat(probeComment(t.commentId(), "key share")).isEqualTo(GRANTED);
            assertThat(probeComment(t.commentId(), "share")).as("FOR SHARE 끼리는 충돌하지 않는다").isEqualTo(GRANTED);
            assertThat(probeComment(t.commentId(), "no key update")).as("완료의 FOR SHARE 가 빠지면 여기서 통과해 버린다").isEqualTo(LOCK_NOT_AVAILABLE);
            assertThat(probeComment(t.commentId(), "update")).isEqualTo(LOCK_NOT_AVAILABLE);
        }
        assertThat(completion.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.APPLIED);
        assertAudit("RT-49 완료");
    }

    @Test
    @DisplayName("등록: 부모 댓글 행에 FOR SHARE — SHARE 탐침은 통과, NO KEY UPDATE 는 충돌(부모 삭제와 직렬화). 예산·작업 INSERT 는 그 뒤에 온다")
    void registrationHoldsParentCommentForShare() throws Exception {
        Future<JsonNode> registration;
        // AI 행위자 행을 FOR UPDATE 로 쥐면 등록의 작업 INSERT(FK KEY SHARE)가 부모 FOR SHARE 와 댓글 INSERT·예산 upsert 를 지난 뒤에 막힌다.
        try (HeldTransaction actorLock = new HeldTransaction(transactionManager, pool, () ->
                jdbc.sql("select id from actors where id = :id for update").param("id", com.bantero.support.DbFixtures.AI).query(UUID.class).single())) {
            registration = pool.submit(() -> sendExpecting(201, UUID.randomUUID(), "락 모드 탐침 " + UUID.randomUUID(), nasaRoot));
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_reply_jobs");
            assertThat(probeComment(nasaRoot, "key share")).isEqualTo(GRANTED);
            assertThat(probeComment(nasaRoot, "share")).isEqualTo(GRANTED);
            assertThat(probeComment(nasaRoot, "no key update")).isEqualTo(LOCK_NOT_AVAILABLE);
        }
        assertThat(registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertAudit("RT-49 등록");
    }

    @Test
    @DisplayName("기록·종결(F4): 작업 행에 FOR NO KEY UPDATE(R1) — KEY SHARE 탐침은 통과, SHARE 는 충돌. 종결이 예산 해제에서 기다리는 지점에서 확인한다")
    void terminationHoldsJobRowForNoKeyUpdate() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 2 where id = :id").param("id", t.jobId()).update();
        ClaimFailureRecorder recorder = new ClaimFailureRecorder(repo, transactionManager, clock,
                new ClaimFailureRecordSettings(true, 10_000, 15_000, 2, 5000, 60, 300, true), failureGuard);
        Future<ClaimFailureRecorder.Result> termination;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            termination = pool.submit(() -> recorder.record(t.jobId(), new ClaimSeen("QUEUED", 0, 2, today())));
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets");
            assertThat(probeJob(t.jobId(), "key share")).isEqualTo(GRANTED);
            assertThat(probeJob(t.jobId(), "share")).isEqualTo(LOCK_NOT_AVAILABLE);
        }
        assertThat(termination.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.TERMINATED);
        assertAudit("RT-49 종결");
    }

    // ---- C: 예산 행(ai_daily_budgets) 락 모드. 운영 예산 UPDATE 직후 정지점에서 멈춘 동안 별도 연결의 NOWAIT 탐침으로 확인한다 ----
    // UPDATE(비키 컬럼) 와 INSERT … ON CONFLICT DO UPDATE 는 행에 FOR NO KEY UPDATE 를 쥔다: KEY SHARE 탐침은 통과(FOR UPDATE 가 아니다), SHARE·NO KEY UPDATE·UPDATE 는 충돌.
    // 새 행을 만드는 INSERT 경로는 커밋 전 행이 다른 연결에 보이지 않아 탐침할 수 없다(행이 이미 있는 경로만 확인한다). 멱등 키 행은 탐침하지 않는다(RT-51 동시 재전송이 근거).

    private void assertBudgetRowHeldAsNoKeyUpdate(LocalDate d) throws Exception {
        assertThat(probeBudget(d, "key share")).as("예산 행이 FOR UPDATE 로 격상되면 KEY SHARE 탐침이 충돌한다").isEqualTo(GRANTED);
        assertThat(probeBudget(d, "share")).isEqualTo(LOCK_NOT_AVAILABLE);
        assertThat(probeBudget(d, "no key update")).isEqualTo(LOCK_NOT_AVAILABLE);
        assertThat(probeBudget(d, "update")).isEqualTo(LOCK_NOT_AVAILABLE);
    }

    @Test
    @DisplayName("C1: claim 의 예약→소비 UPDATE(budgetConsumeReserved) 뒤 예산 행은 FOR NO KEY UPDATE 로 잠겨 있다")
    void claimConsumeReservedHoldsBudgetRowForNoKeyUpdate() throws Exception {
        trigger();
        Future<ClaimResult> claim;
        try (var gate = com.bantero.support.PausePoints.hold(dataSource, com.bantero.support.PausePoints.budgetKey(today()))) {
            claim = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "consumed_calls = consumed_calls + 1");
            assertBudgetRowHeldAsNoKeyUpdate(today());
            gate.open();
        }
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertAudit("C1");
    }

    @Test
    @DisplayName("C2: 재시도 claim 의 소비 upsert(budgetConsumeNew, ON CONFLICT DO UPDATE) 뒤 예산 행도 FOR NO KEY UPDATE 다")
    void claimConsumeNewUpsertHoldsBudgetRowForNoKeyUpdate() throws Exception {
        trigger();
        ClaimResult.Claimed first = claimOne();
        completer.transientFailure(first, completer.newDeadline()); // QUEUED + backoff, 예약 없음
        clock.set(T0.plusSeconds(40));
        Future<ClaimResult> retry;
        try (var gate = com.bantero.support.PausePoints.hold(dataSource, com.bantero.support.PausePoints.budgetKey(today()))) {
            retry = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "consumed_calls = ai_daily_budgets.consumed_calls + 1");
            assertBudgetRowHeldAsNoKeyUpdate(today());
            gate.open();
        }
        assertThat(retry.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertAudit("C2");
    }

    @Test
    @DisplayName("C3: 실제 등록의 예약 upsert(reserveBudget, ON CONFLICT DO UPDATE) 뒤 예산 행은 FOR NO KEY UPDATE 다")
    void registrationReserveUpsertHoldsBudgetRowForNoKeyUpdate() throws Exception {
        trigger(); // 오늘 예산 행이 이미 있어 두 번째 등록은 upsert 의 UPDATE 경로다
        Future<JsonNode> registration;
        try (var gate = com.bantero.support.PausePoints.hold(dataSource, com.bantero.support.PausePoints.budgetKey(today()))) {
            registration = pool.submit(() -> sendExpecting(201, UUID.randomUUID(), "예산 락 모드 " + UUID.randomUUID(), nasaRoot));
            HeldTransaction.awaitBlocked(jdbc, "reserved_calls = ai_daily_budgets.reserved_calls + 1");
            assertBudgetRowHeldAsNoKeyUpdate(today());
            gate.open();
        }
        assertThat(registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertAudit("C3");
    }

    @Test
    @DisplayName("C4: 종결의 예약 해제 UPDATE(budgetRelease) 뒤 예산 행은 FOR NO KEY UPDATE 다")
    void terminationReleaseHoldsBudgetRowForNoKeyUpdate() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 2 where id = :id").param("id", t.jobId()).update();
        ClaimFailureRecorder recorder = new ClaimFailureRecorder(repo, transactionManager, clock,
                new ClaimFailureRecordSettings(true, 10_000, 15_000, 2, 5000, 60, 300, true), failureGuard);
        Future<ClaimFailureRecorder.Result> termination;
        try (var gate = com.bantero.support.PausePoints.hold(dataSource, com.bantero.support.PausePoints.budgetKey(today()))) {
            termination = pool.submit(() -> recorder.record(t.jobId(), new ClaimSeen("QUEUED", 0, 2, today())));
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets set reserved_calls = reserved_calls - 1");
            assertBudgetRowHeldAsNoKeyUpdate(today());
            gate.open();
        }
        assertThat(termination.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.TERMINATED);
        assertAudit("C4");
    }
}
