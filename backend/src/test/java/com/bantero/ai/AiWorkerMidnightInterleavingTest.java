package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DeadlockProbe;
import com.bantero.support.HeldTransaction;
import com.bantero.support.MutableClock;
import com.bantero.support.PausePoints;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * PR ④ P0 RT-46(자정 횡단)과 P1(시계가 다른 워커 둘). 운영 등록 서비스(MockMvc)·claim·완료를 그대로 쓰고 예산 행 락 대기를 외부 트랜잭션·정지점으로 통제한다.
 * 날짜: 등록은 DAY1 23:59 에, claim·재시도는 DAY2 에 한다. E(DAY2) 행의 한도(limit_calls)는 시험이 미리 만든 행으로 정한다(행이 처음 만들어질 때의 값으로 고정되므로).
 */
class AiWorkerMidnightInterleavingTest extends AiConcurrencyTestBase {

    private static final Instant DAY1_2359 = Instant.parse("2026-11-01T23:59:00Z");
    private static final Instant DAY2_0001 = Instant.parse("2026-11-02T00:01:00Z");
    private static final LocalDate DAY1 = LocalDate.parse("2026-11-01");
    private static final LocalDate DAY2 = LocalDate.parse("2026-11-02");

    @Autowired AiWorkerRepository repo;
    @Autowired AiSettings aiSettings;
    @Autowired AiWorkerSettings workerSettings;

    /** DAY1 23:59 에 등록한 트리거(예약 날짜 DAY1). */
    private Trigger registeredBeforeMidnight() throws Exception {
        clock.set(DAY1_2359);
        Trigger t = trigger();
        assertThat(budget(DAY1)).containsExactly(1, 0);
        return t;
    }

    /** DAY2 예산 행을 한도 limit, 이미 소비 consumed 로 미리 만든다. */
    private void seedDay2(int consumed, int limit) {
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values (:d, 0, :c, :l)")
                .param("d", DAY2).param("c", consumed).param("l", limit).update();
    }

    private Future<JsonNode> registerAsync() {
        return pool.submit(() -> sendExpecting(201, UUID.randomUUID(), "자정 뒤 등록 " + UUID.randomUUID(), nasaRoot));
    }

    private static final String CLAIM_E = "consumed_calls = ai_daily_budgets.consumed_calls + 1";
    private static final String REGISTER_E = "reserved_calls = ai_daily_budgets.reserved_calls + 1";

    @Test
    @DisplayName("RT-46 인터리빙 A: 자정 뒤 claim(D 해제 → E 소비)과 새 등록(E 예약)이 E 의 마지막 한 칸을 두고 같은 행 락에 줄을 서면, 먼저 줄 선 claim 이 이기고 등록은 NOT_SCHEDULED(BUDGET_LIMIT)다. D 예약은 해제된다")
    void claimQueuedFirstWinsLastSlotOfNextDay() throws Exception {
        Trigger t = registeredBeforeMidnight();
        seedDay2(1, 2); // E 에 남은 칸 1
        clock.set(DAY2_0001);
        Future<ClaimResult> claim;
        Future<JsonNode> registration;
        try (HeldTransaction eLock = holdBudget(DAY2)) {
            claim = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, CLAIM_E); // D 해제는 끝났고 E 소비에서 기다린다
            registration = registerAsync();
            HeldTransaction.awaitBlocked(jdbc, REGISTER_E);
        }
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        JsonNode aiReply = registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply");
        assertThat(aiReply.get("status").asText()).isEqualTo("NOT_SCHEDULED");
        assertThat(aiReply.get("reason").asText()).isEqualTo("BUDGET_LIMIT");
        assertThat(budget(DAY1)).as("전날 D 예약 해제").containsExactly(0, 0);
        assertThat(budget(DAY2)).as("E 는 claim 의 소비로 가득 참").containsExactly(0, 2);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertAudit("RT-46 A", 1);
    }

    @Test
    @DisplayName("RT-46 인터리빙 B: 같은 경쟁에서 등록이 먼저 줄을 서면 등록이 E 의 마지막 칸을 예약하고, claim 은 FAILED(BUDGET_LIMIT) — D 예약은 해제되고 E 는 claim 으로 늘지 않는다")
    void registrationQueuedFirstWinsLastSlotOfNextDay() throws Exception {
        Trigger t = registeredBeforeMidnight();
        seedDay2(1, 2);
        clock.set(DAY2_0001);
        Future<JsonNode> registration;
        Future<ClaimResult> claim;
        try (HeldTransaction eLock = holdBudget(DAY2)) {
            registration = registerAsync();
            HeldTransaction.awaitBlocked(jdbc, REGISTER_E);
            claim = pool.submit(claimer::claim);
            HeldTransaction.awaitBlocked(jdbc, CLAIM_E);
        }
        JsonNode aiReply = registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply");
        assertThat(aiReply.get("status").asText()).isEqualTo("QUEUED");
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.BudgetLimited.class);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("BUDGET_LIMIT");
        assertThat(attempt(t.jobId())).isZero();
        assertThat(budget(DAY1)).as("전날 D 예약은 한도 도달에도 해제된다").containsExactly(0, 0);
        assertThat(budget(DAY2)).as("E: 소비 1 유지, 새 등록의 예약 1").containsExactly(1, 1);
        assertAudit("RT-46 B", 1);
    }

    @Test
    @DisplayName("RT-46 순차: 자정을 넘는 재시도 — 1회차는 DAY1 예약을 소비하고 Transient 로 QUEUED, DAY2 재시도는 예약 없이 DAY2 에서 한 칸 소비한다(소비 합 = attempt 합)")
    void retryAcrossMidnightConsumesNextDay() throws Exception {
        Trigger t = registeredBeforeMidnight();
        clock.set(DAY1_2359.plusSeconds(5));
        ClaimResult.Claimed first = claimOne();
        assertThat(budget(DAY1)).containsExactly(0, 1);
        assertThat(completer.transientFailure(first, completer.newDeadline())).isEqualTo(CompletionOutcome.APPLIED_TERMINAL);
        assertThat(status(t.jobId())).isEqualTo("QUEUED");
        assertThat(job(t.jobId()).get("reserved_budget_date")).as("재시도 슬롯은 예약 없음").isNull();

        clock.set(DAY2_0001);
        ClaimResult.Claimed second = claimOne();
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(budget(DAY1)).containsExactly(0, 1);
        assertThat(budget(DAY2)).containsExactly(0, 1);
        assertThat(complete(second)).isEqualTo(CompletionOutcome.APPLIED);
        assertAudit("RT-46 재시도");
    }

    @Test
    @DisplayName("RT-46 순차: 자정을 넘는 재시도가 E 한도 도달이면 FAILED(BUDGET_LIMIT) — E 는 변하지 않고 attempt 는 1 로 남는다")
    void retryAcrossMidnightHitsNextDayLimit() throws Exception {
        Trigger t = registeredBeforeMidnight();
        clock.set(DAY1_2359.plusSeconds(5));
        ClaimResult.Claimed first = claimOne();
        completer.transientFailure(first, completer.newDeadline());
        seedDay2(2, 2);
        clock.set(DAY2_0001);
        assertThat(claimer.claim()).isInstanceOf(ClaimResult.BudgetLimited.class);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("BUDGET_LIMIT");
        assertThat(attempt(t.jobId())).isEqualTo(1);
        assertThat(budget(DAY2)).containsExactly(0, 2);
        assertAudit("RT-46 재시도 한도", 2);
    }

    @Test
    @DisplayName("P1 시계가 다른 워커 둘: A(DAY2 시계, DAY1 예약 작업: D 해제 → E 소비)와 B(DAY1 시계, DAY2 예약 작업: E 소비 → D 해제)가 각자 첫 예산 문장 뒤 정지점에서 행 락을 쥔 채 만나도 둘 다 성공한다 — 교착 0(예외·pg_stat_database 모두)")
    void workersWithSkewedClocksDoNotDeadlock() throws Exception {
        clock.set(DAY1_2359.minusSeconds(11 * 3600)); // DAY1 12:59
        Trigger j1 = trigger();
        clock.set(Instant.parse("2026-11-02T12:00:00Z"));
        Trigger j2 = trigger();
        assertThat(budget(DAY1)).containsExactly(1, 0);
        assertThat(budget(DAY2)).containsExactly(1, 0);
        // A 가 j1(더 이른 가시 시각)을, B 가 j2 를 집도록 가시 시각을 맞춘다. B 의 시계(DAY1 13:00)에서도 j2 는 이미 가시 상태다.
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :t where id = :id").param("t", OffsetDateTime.parse("2026-11-01T12:00:00Z")).param("id", j1.jobId()).update();
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :t where id = :id").param("t", OffsetDateTime.parse("2026-11-01T12:30:00Z")).param("id", j2.jobId()).update();

        MutableClock clockA = new MutableClock(Instant.parse("2026-11-02T12:00:00Z"));
        MutableClock clockB = new MutableClock(Instant.parse("2026-11-01T13:00:00Z"));
        AiJobClaimer a = new AiJobClaimer(repo, aiSettings, workerSettings, clockA, transactionManager);
        AiJobClaimer b = new AiJobClaimer(repo, aiSettings, workerSettings, clockB, transactionManager);

        long deadlocksBefore = DeadlockProbe.settled(jdbc);
        Future<ClaimResult> claimA;
        Future<ClaimResult> claimB;
        try (var gate1 = PausePoints.hold(dataSource, PausePoints.budgetKey(DAY1));
             var gate2 = PausePoints.hold(dataSource, PausePoints.budgetKey(DAY2))) {
            claimA = pool.submit(a::claim);
            HeldTransaction.awaitBlocked(jdbc, "ai_daily_budgets"); // A 의 첫 예산 문장이 정지점에서 행 락을 쥔 채 멈춤
            claimB = pool.submit(b::claim);
            HeldTransaction.awaitBlocked(jdbc, "ai_daily_budgets", 2); // B 도 예산 행(정지점 또는 A 의 행 락)에서 기다린다
            gate1.open();
            gate2.open();
        }
        assertThat(claimA.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(claimB.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(DeadlockProbe.settled(jdbc)).as("pg_stat_database.deadlocks 증가 없음").isEqualTo(deadlocksBefore);
        assertThat(status(j1.jobId())).isEqualTo("RUNNING");
        assertThat(status(j2.jobId())).isEqualTo("RUNNING");
        assertThat(budget(DAY1)).as("j1 예약 해제 + B 의 소비").containsExactly(0, 1);
        assertThat(budget(DAY2)).as("j2 예약 해제 + A 의 소비").containsExactly(0, 1);
        assertAudit("P1 시계 차이");
    }

    // ---- D3: E < D(예약 날짜가 claim 시계 날짜보다 늦음) 방어 분기의 예산 행 락 순서 ----
    //
    // 도달 가능성: 작업의 next_attempt_at 과 예약 날짜 D 는 등록 시점의 같은 Clock 순간에서 정해지고(CommentCreateService:118-124), claim 은 next_attempt_at <= now 인
    // 작업만 집고 now 와 예산 날짜 E 도 같은 순간에서 계산한다(AiJobClaimer:73-76). 그러므로 운영 경로로 집힌 작업은 사실상(timestamptz 마이크로초 반올림의 이론상 예외 제외) 항상 E >= D 이고, E < D 분기는 가시 시각이
    // 앞당겨진 비정상 상태(수동 조작·복원 등)에서만 실행되는 방어 분기다. 아래 시험은 그 비정상 상태를 시딩(next_attempt_at 을 앞당김)한 뒤 운영 AiJobClaimer 를 서로 다른
    // Clock 으로 실행하며, 경합과 락 대기는 실제 PostgreSQL 에서 만든다(복사 SQL 을 쓰지 않는다). 운영 경로 도달 가능성을 입증하는 시험이 아니다.

    private void seedDay1(int consumed, int limit) {
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values (:d, 0, :c, :l)")
                .param("d", DAY1).param("c", consumed).param("l", limit).update();
    }

    /** DAY2 12:00 에 등록(D=DAY2)한 뒤 가시 시각을 DAY1 12:30 으로 앞당겨(비정상 상태 시딩) DAY1 13:00 시계의 claim 이 집을 수 있게 한다. */
    private Trigger registeredAheadOfClaimerClock() throws Exception {
        clock.set(Instant.parse("2026-11-02T12:00:00Z"));
        Trigger t = trigger();
        assertThat(budget(DAY2)).containsExactly(1, 0);
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :t where id = :id").param("t", OffsetDateTime.parse("2026-11-01T12:30:00Z")).param("id", t.jobId()).update();
        return t;
    }

    private AiJobClaimer claimerWithClock(Instant now) {
        return new AiJobClaimer(repo, aiSettings, workerSettings, new MutableClock(now), transactionManager);
    }

    @Test
    @DisplayName("D3-1: E<D 에서 claim 은 이른 날짜 E 의 예산 행 락을 늦은 날짜 D 의 락보다 먼저 쥔다 — D 해제에서 멈춘 동안 E 행은 이미 잠겨 있고(탐침 55P03) 둘 다 커밋 뒤 정합(E 소비 1, D 해제)")
    void claimLocksEarlierDateBeforeLaterDate() throws Exception {
        Trigger t = registeredAheadOfClaimerClock();
        seedDay1(0, 30); // E 행이 있어야 탐침할 수 있다
        AiJobClaimer behindClaimer = claimerWithClock(Instant.parse("2026-11-01T13:00:00Z"));
        Future<ClaimResult> claim;
        try (var gateD = PausePoints.hold(dataSource, PausePoints.budgetKey(DAY2))) { // D(늦은 날짜) 행을 갱신한 직후에 멈춘다
            claim = pool.submit(behindClaimer::claim);
            HeldTransaction.awaitBlocked(jdbc, "update ai_daily_budgets set reserved_calls = reserved_calls - 1");
            assertThat(probeBudget(DAY1, "no key update")).as("E(DAY1) 행은 D 를 갱신하기 전에 이미 잠겨 있어야 한다 — D 를 먼저 잠그는 구현이면 여기서 통과한다").isEqualTo("55P03");
            assertThat(probeBudget(DAY2, "no key update")).as("D(DAY2) 행도 잠겨 있다").isEqualTo("55P03");
            gateD.open();
        }
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(budget(DAY1)).as("E 소비 1").containsExactly(0, 1);
        assertThat(budget(DAY2)).as("D 예약 해제").containsExactly(0, 0);
        assertAudit("D3-1");
    }

    @Test
    @DisplayName("D3-2: E<D claim 이 E 행을 쥐고 멈춘 동안 도착한 실제 등록(E 날짜)은 E 행에서 기다렸다가 이어서 예약한다 — E: 예약 1(새 작업)·소비 1, D: 해제로 0")
    void registrationOnEarlierDateWaitsForBehindClaim() throws Exception {
        Trigger t = registeredAheadOfClaimerClock();
        seedDay1(0, 30);
        AiJobClaimer behindClaimer = claimerWithClock(Instant.parse("2026-11-01T13:00:00Z"));
        Future<ClaimResult> claim;
        Future<JsonNode> registration;
        try (var gateE = PausePoints.hold(dataSource, PausePoints.budgetKey(DAY1))) { // E 를 갱신한 직후에 멈춘다(E 락을 쥔 채)
            claim = pool.submit(behindClaimer::claim);
            HeldTransaction.awaitBlocked(jdbc, CLAIM_E);
            clock.set(Instant.parse("2026-11-01T13:30:00Z")); // 등록은 DAY1 에 한다
            registration = registerAsync();
            HeldTransaction.awaitBlocked(jdbc, REGISTER_E); // E 행 락에서 기다린다
            assertThat(registration.isDone()).isFalse();
            gateE.open();
        }
        assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        assertThat(registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(budget(DAY1)).containsExactly(1, 1);
        assertThat(budget(DAY2)).containsExactly(0, 0);
        assertAudit("D3-2");
    }

    @Test
    @DisplayName("D3-3: E<D 에서 E 가 한도에 도달해 있으면 FAILED(BUDGET_LIMIT) — D 예약은 해제되고 E 는 변하지 않으며 attempt 는 0 이다(날짜별 정합성)")
    void behindClaimAtEarlierDateLimitReleasesLaterDateReservation() throws Exception {
        Trigger t = registeredAheadOfClaimerClock();
        seedDay1(2, 2);
        assertThat(claimerWithClock(Instant.parse("2026-11-01T13:00:00Z")).claim()).isInstanceOf(ClaimResult.BudgetLimited.class);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("BUDGET_LIMIT");
        assertThat(attempt(t.jobId())).isZero();
        assertThat(budget(DAY1)).containsExactly(0, 2);
        assertThat(budget(DAY2)).containsExactly(0, 0);
        assertAudit("D3-3", 2);
    }
}
