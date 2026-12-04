package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bantero.ai.AiReplyWorker.RunResult;
import com.bantero.ai.ClaimFailureRecorder.Outcome;
import com.bantero.ai.WorkerCircuitBreaker.State;
import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * F4 3a(B 보류, 설계 §8·§13 #4) 실제 PostgreSQL 시험. 예산 정합성 문제로 claim 이 롤백되면 별도 트랜잭션에서 작업의 가시 시각만 1시간 미루고
 * 상태·시도·실패 횟수·예약 날짜·예산은 바꾸지 않는다. 실제 QUEUED·RUNNING pick SQL 이 보류 시각을 지키는지, 보류 성공·경합·fencing 실패·DB 오류·서킷 open 을 구분해 확인한다.
 * 보류가 실패하면 같은 작업이 다시 선택되는 반복은 완전히 해소되지 않는다(진단·서킷 입력만 한다) — 이 시험은 그 한계도 그대로 확인한다.
 */
class AiWorkerBudgetHoldTest extends AiWorkerTestBase {

    private static final long HOLD = 3600;

    @MockitoSpyBean AiWorkerRepository repo;
    @Autowired ClaimFailureRecorder recorder;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager tm;

    private final Logger classLogger = (Logger) LoggerFactory.getLogger(ClaimFailureLogger.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        classLogger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        classLogger.detachAppender(appender);
    }

    /** 예약 한 칸을 가진 QUEUED 작업을 만든 뒤 예산 행의 예약 수를 0 으로 만든다: claim 의 (b) 가 0행이 되어 BUDGET_B 불변식 위반 → BUDGET_INCONSISTENT. */
    private Trigger inconsistentQueued() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_daily_budgets set reserved_calls = 0 where budget_date_utc = :d").param("d", day(T0)).update();
        return t;
    }

    private Instant nextAttempt(UUID id) {
        return instant(job(id).get("next_attempt_at"));
    }

    private Instant lease(UUID id) {
        return instant(job(id).get("lease_until"));
    }

    private int count(UUID id) {
        return ((Number) job(id).get("claim_failure_count")).intValue();
    }

    /** 가시 시각 컬럼과 갱신 시각을 뺀 행의 모든 값. 보류가 건드리면 안 되는 것들이다. */
    private Map<String, Object> untouched(UUID id) {
        Map<String, Object> row = new java.util.HashMap<>(job(id));
        row.remove("next_attempt_at");
        row.remove("lease_until");
        row.remove("updated_at");
        return row;
    }

    private boolean logged(Level level, String needle) {
        return appender.list.stream().anyMatch(e -> e.getLevel() == level && e.getFormattedMessage().contains(needle));
    }

    // ---- 보류 성공 + 실제 pick SQL 이 보류 시각을 지킨다 ----

    @Test
    @DisplayName("QUEUED: 예산 불일치로 claim 이 롤백되면 next_attempt_at 만 +1시간. 상태·시도·실패 횟수·예약 날짜·예산은 불변이고 ERROR 가 남는다. 실제 pickQueued 는 보류 시각 전까지 건너뛴다")
    void queuedHeldAndPickRespectsIt() throws Exception {
        Trigger t = inconsistentQueued();
        Map<String, Object> before = untouched(t.jobId());
        assertThat(budget(day(T0))).containsExactly(0, 0);

        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);

        assertThat(nextAttempt(t.jobId())).as("가시 시각만 +1시간").isEqualTo(T0.plusSeconds(HOLD));
        assertThat(untouched(t.jobId())).as("상태·시도·실패 횟수·예약 날짜·failure_code 등 나머지는 불변").isEqualTo(before);
        assertThat(count(t.jobId())).as("실패 횟수는 올리지 않는다(카운터 비집계)").isZero();
        assertThat(budget(day(T0))).as("예산 카운터 불변(임의 해제·보정 없음)").containsExactly(0, 0);
        assertThat(client.calls).isEmpty();
        assertThat(logged(Level.ERROR, "BUDGET_INCONSISTENT")).as("분류 ERROR").isTrue();
        assertThat(logged(Level.WARN, "예산 정합성 문제로 작업 보류")).as("보류 로그").isTrue();

        clock.set(T0.plusSeconds(HOLD - 1));
        assertThat(worker.runOnce()).as("보류 시각 직전까지는 선택되지 않는다(실제 pickQueued)").isEqualTo(RunResult.IDLE);
        assertThat(nextAttempt(t.jobId())).isEqualTo(T0.plusSeconds(HOLD));
    }

    @Test
    @DisplayName("보류 중인 poison 은 정상 작업의 앞을 막지 않고, 보류가 지나면 다시 선택되며 같은 방식으로 다시 보류된다(조사 전까지 1시간 주기로 ERROR)")
    void healthyJobPassesAndRetriedAfterHold() throws Exception {
        Trigger bad = inconsistentQueued();
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);

        Trigger healthy = trigger(); // 예약 한 칸 새로 생김
        assertThat(worker.runOnce()).as("보류 중인 작업을 건너뛰고 정상 작업을 처리").isEqualTo(RunResult.PROCESSED);
        assertThat(status(healthy.jobId())).isEqualTo("SUCCEEDED");
        assertThat(status(bad.jobId())).isEqualTo("QUEUED");

        clock.set(T0.plusSeconds(HOLD + 1));
        assertThat(worker.runOnce()).as("보류가 지나면 다시 선택돼 다시 실패하고 다시 보류").isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(nextAttempt(bad.jobId())).isEqualTo(T0.plusSeconds(HOLD + 1 + HOLD));
        assertThat(count(bad.jobId())).isZero();
        assertThat(attempt(bad.jobId())).isZero();
    }

    @Test
    @DisplayName("RUNNING(lease 만료 복구 중 예산 정합성 오류, SQLState 23514): lease_until 만 +1시간, 상태·시도·예산 불변. 실제 pickExpiredRunning 이 보류 시각을 지킨다")
    void runningHeldAndPickRespectsIt() throws Exception {
        Trigger t = trigger();
        claimOne(); // RUNNING attempt 1, 예산 소비
        assertThat(budget(day(T0))).containsExactly(0, 1);
        Map<String, Object> before = untouched(t.jobId());
        doThrow(new DataIntegrityViolationException("x", new SQLException("r", "23514"))).when(repo).budgetConsumeNew(any(), anyInt());
        clock.set(T0.plusSeconds(91)); // lease(90초) 만료

        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);

        assertThat(lease(t.jobId())).isEqualTo(T0.plusSeconds(91 + HOLD));
        assertThat(untouched(t.jobId())).isEqualTo(before);
        assertThat(count(t.jobId())).isZero();
        assertThat(budget(day(T0))).containsExactly(0, 1);

        clock.set(T0.plusSeconds(91 + HOLD - 1));
        assertThat(worker.runOnce()).as("보류 시각 전에는 선택되지 않는다").isEqualTo(RunResult.IDLE);
    }

    // ---- fencing 실패·경합 ----

    @Test
    @DisplayName("fencing 실패: claim 이 이미 커밋돼 세대가 바뀐 작업에 낡은 seen 으로 보류하면 SUPERSEDED(정상 경합), 작업 행은 상대가 쓴 값 그대로")
    void staleSeenIsSuperseded() throws Exception {
        Trigger t = trigger();
        claimOne(); // RUNNING attempt 1
        Instant leaseBefore = lease(t.jobId());
        Map<String, Object> before = job(t.jobId());
        ClaimFailureRecorder.Result r = recorder.hold(t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0)));
        assertThat(r.outcome()).isEqualTo(Outcome.SUPERSEDED);
        assertThat(job(t.jobId())).isEqualTo(before);
        assertThat(lease(t.jobId())).isEqualTo(leaseBefore);
    }

    @Test
    @DisplayName("그 사이 실패 기록으로 count 가 올라가 있으면 ALREADY_RECORDED(정상 경합, 보류하지 않음). 이미 종료된 작업은 NOT_RECORDABLE")
    void countAdvancedOrTerminalIsNormalRace() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 1 where id = :id").param("id", t.jobId()).update();
        Instant before = nextAttempt(t.jobId());
        assertThat(recorder.hold(t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0))).outcome()).isEqualTo(Outcome.ALREADY_RECORDED);
        assertThat(nextAttempt(t.jobId())).isEqualTo(before);

        Trigger done = trigger();
        jdbc.sql("update ai_reply_jobs set status = 'CANCELLED', reserved_budget_date = null where id = :id").param("id", done.jobId()).update();
        assertThat(recorder.hold(done.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0))).outcome()).isEqualTo(Outcome.NOT_RECORDABLE);
    }

    @Test
    @DisplayName("다른 트랜잭션이 행 락을 쥐고 있으면 lock_timeout 뒤 55P03 → LOCK_BUSY(정상 경합): 재시도하지 않고 작업 행 불변. 락이 풀리면 이어서 보류")
    void lockBusyThenHeldAfterRelease() throws Exception {
        Trigger t = trigger();
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 0, day(T0));
        ClaimFailureRecorder shortLock = new ClaimFailureRecorder(repo, tm, clock, new ClaimFailureRecordSettings(true, 200, 5200, 2, 5000, 60, 300), guard);
        try (RawSession h = new RawSession("holder", dataSource, new Observations("hold", true))) {
            assertThat(h.select("lock", "select id from ai_reply_jobs where id = ? for no key update", t.jobId()).sqlState()).isNull();
            long t0 = System.nanoTime();
            ClaimFailureRecorder.Result r = shortLock.hold(t.jobId(), seen);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(r.outcome()).isEqualTo(Outcome.LOCK_BUSY);
            assertThat(elapsedMs).as("lock_timeout(200ms) 안에서 포기, 재시도 없음").isBetween(150L, 1500L);
            h.rollback();
        }
        assertThat(nextAttempt(t.jobId())).as("경합으로 보류하지 않았으니 시각 불변").isEqualTo(T0);
        assertThat(recorder.hold(t.jobId(), seen).outcome()).as("락이 풀린 뒤에는 보류된다").isEqualTo(Outcome.HELD);
        assertThat(nextAttempt(t.jobId())).isEqualTo(T0.plusSeconds(HOLD));
    }

    // ---- DB 오류: 보류 실패는 진단하고 서킷에 입력한다 (반복은 완전히 해소되지 않는다) ----

    @Test
    @DisplayName("보류 트랜잭션이 DB 오류로 실패하면 작업은 그대로라 같은 작업이 매 폴링 다시 선택되고(반복 미해소), 실패는 ERROR 로 진단되며 서킷 입력이 돼 5회 연속이면 서킷이 열린다")
    void holdFailureIsDiagnosedAndFeedsCircuitButLoopRemains() throws Exception {
        Trigger t = inconsistentQueued();
        doThrow(new DataAccessResourceFailureException("x", new SQLException("r", "08006"))).when(repo).holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any());

        for (int i = 0; i < 5; i++) {
            assertThat(worker.runOnce()).as("같은 작업이 매번 다시 선택된다: " + i).isEqualTo(RunResult.CLAIM_FAILED);
            assertThat(nextAttempt(t.jobId())).as("보류가 실패했으니 시각 불변").isEqualTo(T0);
            assertThat(count(t.jobId())).isZero();
        }
        assertThat(logged(Level.ERROR, "보류 트랜잭션 자체 실패")).isTrue();
        assertThat(guard.breaker().state()).as("보류 실패 5회 연속 → 서킷 open").isEqualTo(State.OPEN);
        assertThat(worker.runOnce()).as("서킷이 열리면 claim 자체를 막는다").isEqualTo(RunResult.CIRCUIT_OPEN);
    }

    // ---- 서킷 open ----

    @Test
    @DisplayName("서킷이 열려 있어도(막지 않는 모드나 열린 직후의 실패) 도착한 BUDGET_INCONSISTENT 는 보류된다. 보류 성공은 서킷 상태를 바꾸지 않는다")
    void heldEvenWhenCircuitOpen() throws Exception {
        Trigger t = inconsistentQueued();
        for (int i = 0; i < 5; i++) {
            guard.onClaimFailure(new ClaimFailure(ClaimPhase.PICK, null, new SQLException("r", "08006")));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        recorder.handle(new ClaimFailure(ClaimPhase.BUDGET_B, t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0)), new ClaimInvariantException("0행")));
        assertThat(nextAttempt(t.jobId())).isEqualTo(T0.plusSeconds(HOLD));
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
    }

    @Test
    @DisplayName("보류는 가시 시각을 줄이지 않는다: 이미 더 먼 시각이면 greatest 로 유지(더 긴 대기 단축 금지)")
    void holdNeverShortensLongerWait() throws Exception {
        Trigger t = trigger();
        jdbc.sql("update ai_reply_jobs set next_attempt_at = :at where id = :id").param("at", java.sql.Timestamp.from(T0.plusSeconds(10 * HOLD))).param("id", t.jobId()).update();
        assertThat(recorder.hold(t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0))).outcome()).isEqualTo(Outcome.HELD);
        assertThat(nextAttempt(t.jobId())).isEqualTo(T0.plusSeconds(10 * HOLD));
    }

    @Test
    @DisplayName("RUNNING 도 greatest 로 lease_until 을 단축하지 않는다(이미 더 먼 lease 면 유지)")
    void runningHoldNeverShortensLongerLease() throws Exception {
        Trigger t = trigger();
        claimOne(); // RUNNING attempt 1
        jdbc.sql("update ai_reply_jobs set lease_until = :at where id = :id").param("at", java.sql.Timestamp.from(T0.plusSeconds(10 * HOLD))).param("id", t.jobId()).update();
        assertThat(recorder.hold(t.jobId(), new ClaimSeen("RUNNING", 1, 0, null)).outcome()).isEqualTo(Outcome.HELD);
        assertThat(lease(t.jobId())).isEqualTo(T0.plusSeconds(10 * HOLD));
    }

    @Test
    @DisplayName("보류 UPDATE 문장 자체의 fencing: 낡은 세대(status·attempt·count 중 하나라도 다름)로 직접 호출하면 0행이고 행은 변하지 않는다(R1 판정과 별개로 SQL 도 막는다)")
    void holdSqlItselfFencesStaleGenerations() throws Exception {
        Trigger t = trigger(); // QUEUED attempt 0 count 0
        Map<String, Object> before = job(t.jobId());
        java.time.OffsetDateTime until = java.time.OffsetDateTime.ofInstant(T0.plusSeconds(HOLD), java.time.ZoneOffset.UTC);
        java.time.OffsetDateTime now = java.time.OffsetDateTime.ofInstant(T0, java.time.ZoneOffset.UTC);
        assertThat(repo.holdVisibleTime(t.jobId(), "RUNNING", 0, 0, until, now)).as("status 불일치").isZero();
        assertThat(repo.holdVisibleTime(t.jobId(), "QUEUED", 1, 0, until, now)).as("attempt 불일치").isZero();
        assertThat(repo.holdVisibleTime(t.jobId(), "QUEUED", 0, 1, until, now)).as("count 불일치").isZero();
        assertThat(job(t.jobId())).as("세 번 모두 행 불변").isEqualTo(before);
        assertThat(repo.holdVisibleTime(t.jobId(), "QUEUED", 0, 0, until, now)).as("세대가 맞으면 1행").isEqualTo(1);
    }

    @Test
    @DisplayName("보류 UPDATE 는 V2 의 모든 CHECK 를 통과한다(QUEUED attempt 0 의 예약 날짜 유지, RUNNING 의 lease NOT NULL)")
    void holdPassesChecks() throws Exception {
        Trigger t = trigger();
        LocalDate reserved = day(T0);
        assertThat(recorder.hold(t.jobId(), new ClaimSeen("QUEUED", 0, 0, reserved)).outcome()).isEqualTo(Outcome.HELD);
        assertThat(job(t.jobId()).get("reserved_budget_date")).isNotNull();
        Trigger running = trigger(); // 위 작업은 이미 보류돼 선택되지 않으므로 새 작업을 RUNNING 으로 만든다
        claimOne();
        assertThat(status(running.jobId())).isEqualTo("RUNNING");
        assertThat(recorder.hold(running.jobId(), new ClaimSeen("RUNNING", 1, 0, null)).outcome()).isEqualTo(Outcome.HELD);
        assertThat(lease(running.jobId())).isEqualTo(T0.plusSeconds(HOLD));
    }
}
