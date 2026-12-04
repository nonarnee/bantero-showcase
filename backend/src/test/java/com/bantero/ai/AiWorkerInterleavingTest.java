package com.bantero.ai;

import static com.bantero.support.DbFixtures.HUMAN;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.comment.CommentDeleteService;
import com.bantero.support.HeldTransaction;
import com.bantero.support.PausePoints;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * PR ④ P0: 운영 claim·완료·삭제 서비스의 서비스 수준 인터리빙(실제 PostgreSQL 17.11). 락 대기는 외부 트랜잭션·정지점으로 만들고 pg_stat_activity 로 확인한 뒤에 풀며,
 * 경합이 실제로 일어났음은 결과로 증명한다(예: claim 이 삭제된 트리거를 보고도 RUNNING 으로 커밋). 단일 실행 관찰이며 교착 부재의 증명이 아니다.
 */
class AiWorkerInterleavingTest extends AiConcurrencyTestBase {

    @Autowired CommentDeleteService deleteService;
    @Autowired AiWorkerRepository repo;
    @Autowired ClaimFailureGuard failureGuard;

    /** 종결을 켠 기록기(기본 설정은 꺼짐이라 시험이 직접 만든다). lockMs 는 락 대기 초과(55P03)까지의 시간이다. */
    private ClaimFailureRecorder terminalRecorder(long lockMs) {
        return new ClaimFailureRecorder(repo, transactionManager, clock, new ClaimFailureRecordSettings(true, lockMs, lockMs + 5000, 2, 5000, 60, 300, true), failureGuard);
    }

    private Future<tools.jackson.databind.JsonNode> registerAsync() {
        return pool.submit(() -> sendExpecting(201, UUID.randomUUID(), "동시 등록 " + UUID.randomUUID(), nasaRoot));
    }

    private LocalDate today() {
        return day(T0);
    }

    private long deletedTriggers(UUID commentId) {
        return count("select count(*) from comments where id = '" + commentId + "' and status = 'DELETED'");
    }

    // ---- N1: claim ↔ 트리거 삭제 (락 없는 트리거 읽기 뒤 삭제가 커밋되는 틈) ----

    @Test
    @DisplayName("N1: claim 이 트리거를 ACTIVE 로 읽은 뒤 예산 행에서 기다리는 동안 삭제가 커밋돼도 claim 은 RUNNING 으로 커밋되고(슬롯 1칸 소비), 완료가 DELETED 를 보고 CANCELLED 로 닫는다. AI 댓글은 없다")
    void deleteBetweenTriggerReadAndClaimCommit() throws Exception {
        Trigger t = trigger();
        assertThat(budget(today())).containsExactly(1, 0);
        Future<ClaimResult> claim;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            claim = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets"); // 작업 행 락을 쥐고 트리거를 ACTIVE 로 읽은 뒤 예산 UPDATE 에서 기다린다
            pool.submit(() -> deleteService.delete(HUMAN, t.commentId())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS); // claim 이 댓글 락을 쥐지 않으므로 막히지 않는다
            assertThat(deletedTriggers(t.commentId())).as("삭제는 claim 이 끝나기 전에 커밋됐다").isEqualTo(1);
            assertThat(claim.isDone()).isFalse();
        }
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("삭제된 트리거를 읽은 것이 아니라 삭제 전 ACTIVE 를 읽었다").isInstanceOf(ClaimResult.Claimed.class);
        ClaimResult.Claimed claimed = (ClaimResult.Claimed) claim.get();
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(budget(today())).as("예약 → 소비 한 칸").containsExactly(0, 1);

        assertThat(complete(claimed)).isEqualTo(CompletionOutcome.APPLIED_CANCELLED);
        assertThat(status(t.jobId())).isEqualTo("CANCELLED");
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertThat(attempt(t.jobId())).isEqualTo(1);
        assertThat(budget(today())).as("취소돼도 이미 소비한 슬롯은 돌려주지 않는다(P1: 소비된 호출을 소급 취소하지 않는다)").containsExactly(0, 1);
        assertAudit("N1");
    }

    // ---- N5: 같은 job·attempt 의 동시 완료 ----

    @Test
    @DisplayName("N5: 같은 job·attempt 의 완료 두 건이 작업 행 UPDATE 에서 함께 기다리다 풀려도 AI 댓글은 정확히 1개, 하나는 APPLIED 이고 다른 하나는 ALREADY_APPLIED 다")
    void twoCompletionsOfSameAttemptYieldOneComment() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed claimed = claimOne();
        Future<CompletionOutcome> first;
        Future<CompletionOutcome> second;
        try (HeldTransaction jobLock = holdJob(t.jobId())) {
            first = pool.submit(() -> complete(claimed));
            second = pool.submit(() -> complete(claimed));
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast", 2); // 두 완료 모두 트리거 FOR SHARE 를 지나 작업 UPDATE 에서 기다린다
            assertThat(first.isDone() || second.isDone()).isFalse();
        }
        CompletionOutcome a = first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        CompletionOutcome b = second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(java.util.List.of(a, b)).containsExactlyInAnyOrder(CompletionOutcome.APPLIED, CompletionOutcome.ALREADY_APPLIED);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertAudit("N5");
    }

    // ---- N3: 종결·lease 복구 ↔ 낡은 워커의 늦은 완료 ----

    @Test
    @DisplayName("N3-a: lease 복구 claim 이 작업 행을 쥔 채 예산에서 기다리는 동안 낡은 워커(attempt 1)의 완료가 도착해도, 복구가 커밋된 뒤 완료는 SUPERSEDED 다. 댓글 0, 작업은 attempt 2 RUNNING")
    void staleCompletionLosesToRecoveryClaim() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed stale = claimOne(); // attempt 1, lease = T0+90s
        clock.set(T0.plusSeconds(200)); // lease 만료
        Future<ClaimResult> recovery;
        Future<CompletionOutcome> lateCompletion;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets"); // 복구가 작업 행 락을 쥐고 예산 (d) 에서 기다린다
            lateCompletion = pool.submit(() -> complete(stale));
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast"); // 낡은 완료가 작업 행 UPDATE 에서 기다린다
            assertThat(lateCompletion.isDone()).isFalse();
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(lateCompletion.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.SUPERSEDED);
        Map<String, Object> row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("RUNNING");
        assertThat(((Number) row.get("attempt_count")).intValue()).isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertAudit("N3-a");
    }

    // ---- N3-b/c: 종결 ↔ 낡은 워커의 늦은 완료 / lease 복구 claim ----

    /** 완료 직전 RUNNING(attempt 1) 작업을 만들고 claim 실패 횟수를 2 로 맞춘다(다음 실패가 3회째 종결). */
    private ClaimResult.Claimed runningWithTwoClaimFailures(Trigger t) {
        ClaimResult.Claimed running = claimOne();
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 2 where id = :id").param("id", t.jobId()).update();
        return running;
    }

    private static final ClaimSeen SEEN_RUNNING = new ClaimSeen("RUNNING", 1, 2, null);

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"transient", "skip"})
    @DisplayName("N3-a2: 복구 claim 이 작업 행을 쥔 채 기다리는 동안 낡은 워커의 Transient·Skip 종료도, 복구가 커밋된 뒤 FENCED_NOOP 이다 — 복구된 attempt 2 RUNNING 을 QUEUED·SKIPPED 로 되돌리지 않는다")
    void staleNonReplyTransitionsAreFencedByRecoveryClaim(String variant) throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed stale = claimOne();
        clock.set(T0.plusSeconds(200));
        Future<ClaimResult> recovery;
        Future<CompletionOutcome> late;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets");
            late = "transient".equals(variant)
                    ? pool.submit(() -> completer.transientFailure(stale, completer.newDeadline()))
                    : pool.submit(() -> completer.finish(stale, "SKIPPED", null, completer.newDeadline()));
            HeldTransaction.awaitBlocked(jdbc, "update ai_reply_jobs");
            assertThat(late.isDone()).as(variant).isFalse();
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(late.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as(variant).isEqualTo(CompletionOutcome.FENCED_NOOP);
        assertThat(status(t.jobId())).as(variant).isEqualTo("RUNNING");
        assertThat(attempt(t.jobId())).as(variant).isEqualTo(2);
        assertAudit("N3-a2 " + variant);
    }

    @Test
    @DisplayName("RT-62: claim A 가 정상 행(a=0)을 쥐고 예산에서 기다리는 동안 claim B 는 기다리지 않고 정리 대상 행을 처리한다 — A 는 RUNNING, B 는 Cleaned(FAILED), 서로 방해하지 않는다")
    void cleanupDoesNotBlockNormalClaim() throws Exception {
        Trigger normal = trigger();
        Trigger exhausted = trigger();
        jdbc.sql("update ai_reply_jobs set attempt_count = 2, reserved_budget_date = null, next_attempt_at = :t where id = :id")
                .param("t", java.time.OffsetDateTime.ofInstant(T0.plusSeconds(10), java.time.ZoneOffset.UTC)).param("id", exhausted.jobId()).update();
        jdbc.sql("update ai_daily_budgets set reserved_calls = 1, consumed_calls = 2 where budget_date_utc = :d").param("d", today()).update();
        clock.set(T0.plusSeconds(20));
        Future<ClaimResult> a;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            a = pool.submit(claimer::claim); // 가시 시각이 가장 이른 정상 행을 집고 예산에서 기다린다
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets");
            assertThat(pool.submit(claimer::claim).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("B: A 의 행을 건너뛰고 정리 대상을 처리").isInstanceOf(ClaimResult.Cleaned.class);
        }
        assertThat(a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(status(normal.jobId())).isEqualTo("RUNNING");
        assertThat(job(exhausted.jobId()).get("failure_code")).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertAudit("RT-62");
    }

    @Test
    @DisplayName("N3-b1: 완료가 먼저 작업 행 락에 줄을 서고 종결이 뒤따르면 완료가 이긴다 — 종결은 NOT_RECORDABLE, 작업 SUCCEEDED·댓글 1·claim_failure_count 2 유지")
    void completionQueuedBeforeTerminationWins() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed running = runningWithTwoClaimFailures(t);
        ClaimFailureRecorder recorder = terminalRecorder(10_000);
        Future<CompletionOutcome> completion;
        Future<ClaimFailureRecorder.Result> termination;
        try (HeldTransaction jobLock = holdJob(t.jobId())) {
            completion = pool.submit(() -> complete(running));
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast");
            termination = pool.submit(() -> recorder.record(t.jobId(), SEEN_RUNNING));
            HeldTransaction.awaitBlocked(jdbc, "select status, attempt_count, claim_failure_count"); // 기록의 R1 이 같은 행 락에서 기다린다
        }
        assertThat(completion.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.APPLIED);
        assertThat(termination.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.NOT_RECORDABLE);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(job(t.jobId()).get("failure_code")).isNull();
        assertThat(((Number) job(t.jobId()).get("claim_failure_count")).intValue()).isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertAudit("N3-b1");
    }

    @Test
    @DisplayName("N3-b2: 종결이 먼저 줄을 서고 완료가 뒤따르면 종결이 이긴다 — FAILED(CLAIM_FAILED), 늦은 완료는 CLOSED_OTHER 로 아무것도 쓰지 않는다(댓글 0)")
    void terminationQueuedBeforeCompletionWins() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed running = runningWithTwoClaimFailures(t);
        ClaimFailureRecorder recorder = terminalRecorder(10_000);
        Future<ClaimFailureRecorder.Result> termination;
        Future<CompletionOutcome> completion;
        try (HeldTransaction jobLock = holdJob(t.jobId())) {
            termination = pool.submit(() -> recorder.record(t.jobId(), SEEN_RUNNING));
            HeldTransaction.awaitBlocked(jdbc, "select status, attempt_count, claim_failure_count");
            completion = pool.submit(() -> complete(running));
            HeldTransaction.awaitBlocked(jdbc, "context_comment_ids = cast");
        }
        assertThat(termination.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.TERMINATED);
        assertThat(completion.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(CompletionOutcome.CLOSED_OTHER);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("CLAIM_FAILED");
        assertThat(aiCommentsOf(t.jobId())).isZero();
        assertAudit("N3-b2");
    }

    @Test
    @DisplayName("N3-c1: 종결이 작업 행을 쥐고 멈춘 동안 lease 복구 claim 은 기다리지 않고 건너뛰고(Empty), 종결이 끝나면 FAILED(CLAIM_FAILED) 로 남아 다시 선택되지 않는다")
    void recoveryClaimSkipsRowHeldByTermination() throws Exception {
        Trigger t = trigger();
        runningWithTwoClaimFailures(t);
        jdbc.sql("update ai_reply_jobs set lease_until = :l where id = :id").param("l", java.time.OffsetDateTime.ofInstant(T0.minusSeconds(60), java.time.ZoneOffset.UTC)).param("id", t.jobId()).update(); // lease 만료
        ClaimFailureRecorder recorder = terminalRecorder(10_000);
        Future<ClaimFailureRecorder.Result> termination;
        try (var gate = PausePoints.hold(dataSource, PausePoints.jobKey(t.jobId()))) {
            termination = pool.submit(() -> recorder.record(t.jobId(), SEEN_RUNNING));
            HeldTransaction.awaitBlocked(jdbc, "claim_failure_count = claim_failure_count + 1"); // 종결 UPDATE 후 정지점에서 행 락을 쥔 채 멈춤
            long t0 = System.nanoTime();
            assertThat(pool.submit(claimer::claim).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("SKIP LOCKED: 대기 없이 건너뜀").isInstanceOf(ClaimResult.Empty.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).as("복구 claim 이 기다리지 않았다").isLessThan(5_000);
            gate.open();
        }
        assertThat(termination.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.TERMINATED);
        assertThat(claimer.claim()).as("종결된 작업은 다시 선택되지 않는다").isInstanceOf(ClaimResult.Empty.class);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertAudit("N3-c1");
    }

    @Test
    @DisplayName("N3-c2: lease 복구 claim 이 작업 행을 쥔 채 예산에서 기다리는 동안 도착한 종결은 복구가 커밋된 뒤 SUPERSEDED 다 — 작업은 attempt 2 RUNNING, CLAIM_FAILED 로 닫히지 않는다")
    void terminationLosesToRecoveryClaim() throws Exception {
        Trigger t = trigger();
        runningWithTwoClaimFailures(t);
        clock.set(T0.plusSeconds(200)); // lease 만료
        ClaimFailureRecorder recorder = terminalRecorder(10_000);
        Future<ClaimResult> recovery;
        Future<ClaimFailureRecorder.Result> termination;
        try (HeldTransaction budgetLock = holdBudget(today())) {
            recovery = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets");
            termination = pool.submit(() -> recorder.record(t.jobId(), SEEN_RUNNING));
            HeldTransaction.awaitBlocked(jdbc, "select status, attempt_count, claim_failure_count");
        }
        assertThat(recovery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(termination.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.SUPERSEDED);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(attempt(t.jobId())).isEqualTo(2);
        assertThat(job(t.jobId()).get("failure_code")).isNull();
        assertAudit("N3-c2");
    }

    // ---- N2: 실제 등록 서비스·claim 취소 ↔ 종결의 예산 행 경합 ----

    @Test
    @DisplayName("N2-a: 등록이 예산 행을 쥔 채(커밋 전) 멈춘 동안 종결은 예산 해제에서 기다리다 TERMINATION_BUDGET_LOCK_BUSY 로 전체 롤백된다(작업 행 전체 불변). 등록이 끝난 뒤 재시도하면 종결되고 예약은 정확하다")
    void terminationWaitsForRegistrationHoldingBudgetRow() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 2 where id = :id").param("id", t.jobId()).update();
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, today());
        Future<tools.jackson.databind.JsonNode> registration;
        try (var gate = PausePoints.hold(dataSource, PausePoints.budgetKey(today()))) {
            registration = registerAsync();
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets"); // 등록이 예산 upsert 뒤 정지점에서 행 락을 쥔 채 멈춤
            Map<String, Object> before = job(t.jobId());
            ClaimFailureRecorder.Result r = terminalRecorder(300).record(t.jobId(), seen);
            assertThat(r.outcome()).isEqualTo(ClaimFailureRecorder.Outcome.TERMINATION_BUDGET_LOCK_BUSY);
            Map<String, Object> after = job(t.jobId());
            assertThat(after.get("status")).as("종결 UPDATE 까지 롤백").isEqualTo("QUEUED");
            assertThat(after.get("claim_failure_count")).isEqualTo(before.get("claim_failure_count"));
            assertThat(after.get("reserved_budget_date")).isEqualTo(before.get("reserved_budget_date"));
            assertThat(after).as("record() 는 롤백까지만 한다(+30초 지연은 handle() 이 별도 트랜잭션으로 적용: 기존 3b 시험)").isEqualTo(before);
            gate.open();
        }
        assertThat(registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertThat(budget(today())).as("원 예약 1 + 등록 예약 1").containsExactly(2, 0);
        assertThat(terminalRecorder(10_000).record(t.jobId(), seen).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.TERMINATED);
        assertThat(budget(today())).as("종결이 원 예약 1 만 해제").containsExactly(1, 0);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertAudit("N2-a");
    }

    @Test
    @DisplayName("N2-b: 종결이 예산 해제 뒤 커밋 전에 멈춘 동안 도착한 실제 등록은 예산 upsert 에서 기다리고, 종결이 커밋되면 이어서 예약한다 — 해제와 예약이 서로 덮지 않는다")
    void registrationWaitsForTerminationHoldingBudgetRow() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 2 where id = :id").param("id", t.jobId()).update();
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, today());
        ClaimFailureRecorder recorder = terminalRecorder(10_000);
        Future<ClaimFailureRecorder.Result> termination;
        Future<tools.jackson.databind.JsonNode> registration;
        try (var gate = PausePoints.hold(dataSource, PausePoints.budgetKey(today()))) {
            termination = pool.submit(() -> recorder.record(t.jobId(), seen));
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets set reserved_calls = reserved_calls - 1"); // 종결이 해제 UPDATE 뒤 정지점에서 멈춤
            registration = registerAsync();
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets"); // 등록이 같은 예산 행에서 기다린다
            assertThat(registration.isDone()).isFalse();
            gate.open();
        }
        assertThat(termination.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).outcome()).isEqualTo(ClaimFailureRecorder.Outcome.TERMINATED);
        assertThat(registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertThat(budget(today())).as("종결로 -1, 등록으로 +1: 새 작업 하나만 예약").containsExactly(1, 0);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertAudit("N2-b");
    }

    @Test
    @DisplayName("N2-c: claim 의 호출 전 취소가 예산 해제 뒤 커밋 전에 멈춘 동안 도착한 실제 등록은 기다렸다가 이어서 예약한다 — 취소된 작업의 예약은 돌아가고 새 예약만 남는다")
    void registrationWaitsForCancelledClaimHoldingBudgetRow() throws Exception {
        Trigger t = trigger();
        pool.submit(() -> deleteService.delete(HUMAN, t.commentId())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Future<ClaimResult> claim;
        Future<tools.jackson.databind.JsonNode> registration;
        try (var gate = PausePoints.hold(dataSource, PausePoints.budgetKey(today()))) {
            claim = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets set reserved_calls = reserved_calls - 1");
            registration = registerAsync();
            HeldTransaction.awaitBlocked(jdbc, "insert into ai_daily_budgets");
            gate.open();
        }
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Cancelled.class);
        assertThat(registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertThat(status(t.jobId())).isEqualTo("CANCELLED");
        assertThat(budget(today())).containsExactly(1, 0);
        assertAudit("N2-c");
    }

    // ---- P1 소형: RT-60·61·64 (정리 B1 의 경쟁, 운영 claim·완료 서비스) ----

    /** 시도 한도(2)에 이른 QUEUED 작업(비정상 상태: 정상 경로에서는 만들어지지 않는다)을 직접 만든다. 예산 장부도 소비 2 로 함께 맞춘다(attempt 2 와 짝). */
    private Trigger exhaustedQueuedJob() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set attempt_count = 2, reserved_budget_date = null where id = :id").param("id", t.jobId()).update();
        jdbc.sql("update ai_daily_budgets set reserved_calls = 0, consumed_calls = 2 where budget_date_utc = :d").param("d", today()).update();
        return t;
    }

    @Test
    @DisplayName("RT-60: 정리(B1)를 하던 claim A 가 작업 행을 쥐고 멈춘 동안 claim B 는 기다리지 않고 Empty 이고, A 가 끝나면 FAILED(ATTEMPTS_EXHAUSTED) 가 한 번만 기록된다")
    void secondClaimSkipsRowBeingCleaned() throws Exception {
        Trigger t = exhaustedQueuedJob();
        Future<ClaimResult> a;
        try (var gate = com.bantero.support.PausePoints.hold(dataSource, com.bantero.support.PausePoints.jobKey(t.jobId()))) {
            a = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "failure_code = 'ATTEMPTS_EXHAUSTED'"); // 정리 UPDATE 뒤 정지점에서 행 락을 쥔 채 멈춤
            long t0 = System.nanoTime();
            assertThat(pool.submit(claimer::claim).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Empty.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).as("B 는 기다리지 않았다").isLessThan(5_000);
            gate.open();
        }
        assertThat(a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Cleaned.class);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertThat(claimer.claim()).isInstanceOf(ClaimResult.Empty.class);
        assertAudit("RT-60");
    }

    @Test
    @DisplayName("RT-61: 정리 UPDATE 를 한 트랜잭션 A 가 롤백하면, 그 사이 건너뛴 claim B 는 Empty 였고 행은 QUEUED(a=MAX)로 돌아와 다음 claim 이 정리한다(건너뜀이 영구 잔류가 아니다)")
    void rolledBackCleanupIsRetriedByNextClaim() throws Exception {
        Trigger t = exhaustedQueuedJob();
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch rollback = new java.util.concurrent.CountDownLatch(1);
        Future<?> a = pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(st -> {
            repo.cleanExhausted(t.jobId(), 2, java.time.OffsetDateTime.ofInstant(T0, java.time.ZoneOffset.UTC));
            held.countDown();
            try {
                rollback.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            st.setRollbackOnly();
        }));
        assertThat(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(pool.submit(claimer::claim).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("A 가 쥔 동안 건너뜀").isInstanceOf(ClaimResult.Empty.class);
        rollback.countDown();
        a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertThat(status(t.jobId())).as("롤백됐으므로 아직 QUEUED").isEqualTo("QUEUED");
        assertThat(claimer.claim()).isInstanceOf(ClaimResult.Cleaned.class);
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertAudit("RT-61");
    }

    @Test
    @DisplayName("RT-64: 정리(B1)가 정지점에서 QUEUED(a=MAX) 행 락을 쥔 채 보류된 동안 도착한 낡은 워커(attempt 1)의 Transient 는 기다리지 않고 FENCED_NOOP 이다(WHERE status='RUNNING' 이 이전 행 버전에서 거짓이라 행 락을 시도하지 않는다) — 정리가 끝난 뒤에도 FAILED(ATTEMPTS_EXHAUSTED) 유지")
    void staleTransientAgainstRowBeingCleanedIsFenced() throws Exception {
        Trigger t = exhaustedQueuedJob();
        UUID agent = (UUID) job(t.jobId()).get("agent_id");
        ClaimResult.Claimed stale = new ClaimResult.Claimed(t.jobId(), 1, t.commentId(), agent, java.time.OffsetDateTime.ofInstant(T0, java.time.ZoneOffset.UTC));
        Future<ClaimResult> cleanup;
        try (var gate = com.bantero.support.PausePoints.hold(dataSource, com.bantero.support.PausePoints.jobKey(t.jobId()))) {
            cleanup = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "failure_code = 'ATTEMPTS_EXHAUSTED'"); // 정리 UPDATE 뒤 정지점에서 행 락을 쥔 채 멈춤
            assertThat(pool.submit(() -> completer.transientFailure(stale, completer.newDeadline())).get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    .as("정리가 아직 끝나지 않았는데도 낡은 Transient 는 기다리지 않고 0행으로 끝난다").isEqualTo(CompletionOutcome.FENCED_NOOP);
            assertThat(cleanup.isDone()).as("그 시점에 정리는 아직 보류 중이다").isFalse();
            gate.open();
        }
        assertThat(cleanup.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Cleaned.class);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("ATTEMPTS_EXHAUSTED");
        assertAudit("RT-64");
    }
}
