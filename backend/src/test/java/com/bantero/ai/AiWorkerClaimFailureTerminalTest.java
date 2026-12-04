package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * F4 3b(종결, 설계 §14·정산표 #28·#29) 실제 PostgreSQL 시험(종결 설정 켜짐). 3회째 claim 실패의 {@code FAILED(CLAIM_FAILED)} 전이와 같은 트랜잭션의 예약 해제,
 * 작업이 쥔 과거 날짜 해제, 예약 없는 경로의 예산 미접근, 해제 0행의 전체 롤백과 3a 보류 연결, 이중 종결, 락 경합(예산 행·작업 행·claim·완료·복구),
 * 예산 락 경합 지연(30초), 속도 상한, Transient 복귀의 count 초기화를 확인한다. 종결 기능은 <b>기본 false</b>이며 이 시험 클래스만 켠다(운영 활성화와 무관).
 */
@TestPropertySource(properties = "bantero.ai.worker.claim-failure-terminal.enabled=true")
class AiWorkerClaimFailureTerminalTest extends AiWorkerTestBase {

    @MockitoSpyBean AiWorkerRepository repo;
    @Autowired ClaimFailureRecorder recorder;
    @Autowired ClaimFailureRecordSettings settings;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager tm;

    private final Logger classLogger = (Logger) LoggerFactory.getLogger(ClaimFailureLogger.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        classLogger.addAppender(appender);
        recorder.resetTerminations();
    }

    @AfterEach
    void detach() {
        classLogger.detachAppender(appender);
    }

    private void poison(UUID triggerCommentId) {
        doThrow(new DataIntegrityViolationException("x", new SQLException("r", "22001"))).when(repo).triggerStatus(eq(triggerCommentId));
    }

    private int count(UUID id) {
        return ((Number) job(id).get("claim_failure_count")).intValue();
    }

    private Instant nextAttempt(UUID id) {
        return instant(job(id).get("next_attempt_at"));
    }

    private void setCount(UUID id, int count) {
        jdbc.sql("update ai_reply_jobs set claim_failure_count = :c where id = :id").param("c", count).param("id", id).update();
    }

    private boolean logged(Level level, String needle) {
        return appender.list.stream().anyMatch(e -> e.getLevel() == level && e.getFormattedMessage().contains(needle));
    }

    private RawSession session() throws Exception {
        return new RawSession("holder", dataSource, new Observations("f4-3b", true));
    }

    private static void lockBudget(RawSession s, LocalDate d) {
        assertThat(s.select("lock-budget", "select budget_date_utc from ai_daily_budgets where budget_date_utc = ? for update", java.sql.Date.valueOf(d)).sqlState()).isNull();
    }

    private static void lockJob(RawSession s, UUID id) {
        assertThat(s.select("lock-job", "select id from ai_reply_jobs where id = ? for no key update", id).sqlState()).isNull();
    }

    private ClaimFailureRecorder shortLockRecorder(long lockMs) {
        return new ClaimFailureRecorder(repo, tm, clock, new ClaimFailureRecordSettings(true, lockMs, lockMs + 5000, 2, 5000, 60, 300, true), guard);
    }

    /** I3·I4: 예약을 쥔 작업 수의 날짜별 합 = 예산 행의 reserved 합. */
    private void assertReservationInvariant() {
        long jobs = count("select count(*) from ai_reply_jobs where reserved_budget_date is not null");
        long reserved = count("select coalesce(sum(reserved_calls), 0) from ai_daily_budgets");
        assertThat(reserved).as("I4: 예산의 reserved 합 = 예약 보유 작업 수").isEqualTo(jobs);
    }

    private static OffsetDateTime at(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    // ---- 기본 동작 ----

    @Test
    @DisplayName("종결 설정은 이 시험에서만 켜졌다(기본 false 는 단위 시험·기존 RT-87 시험이 확인). 3회째 실패는 FAILED(CLAIM_FAILED): count 3, 예약·lease NULL, 예산 reserved −1, 이후 선택되지 않는다")
    void thirdFailureTerminatesAndReleasesReservation() throws Exception {
        assertThat(settings.terminalEnabled()).isTrue();
        Trigger t = trigger();
        poison(t.commentId());
        assertThat(budget(day(T0))).containsExactly(1, 0);

        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(count(t.jobId())).isEqualTo(1);
        clock.set(T0.plusSeconds(61));
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(count(t.jobId())).isEqualTo(2);
        assertThat(status(t.jobId())).as("2회까지는 QUEUED").isEqualTo("QUEUED");
        clock.set(T0.plusSeconds(61 + 301));
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);

        Map<String, Object> row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo("CLAIM_FAILED");
        assertThat(count(t.jobId())).isEqualTo(3);
        assertThat(row.get("reserved_budget_date")).as("예약 날짜 NULL").isNull();
        assertThat(row.get("lease_until")).isNull();
        assertThat(attempt(t.jobId())).as("시도·소비는 바꾸지 않는다").isZero();
        assertThat(budget(day(T0))).as("같은 트랜잭션에서 reserved −1, consumed 불변").containsExactly(0, 0);
        assertReservationInvariant();
        assertThat(client.calls).isEmpty();
        assertThat(aiCommentsOf(t.jobId())).isZero();

        assertThat(recorder.terminationsInWindow()).as("커밋된 종결 1건이 속도 상한 창에 기록됨").isEqualTo(1);
        clock.set(T0.plusSeconds(3 * 86_400));
        assertThat(worker.runOnce()).as("종결된 작업은 다시 선택되지 않는다").isEqualTo(RunResult.IDLE);
        assertThat(logged(Level.ERROR, "claim 실패 3회째 작업 종결")).isTrue();
        assertThat(appender.list.stream().noneMatch(e -> e.getFormattedMessage().contains("질문이에요"))).as("로그에 댓글 본문 없음").isTrue();
    }

    @Test
    @DisplayName("과거 날짜 예약: 작업이 쥔 날짜의 예산만 해제하고 오늘 날짜 예산은 건드리지 않는다")
    void releasesTheDateTheJobHolds() throws Exception {
        Trigger old = trigger(); // T0 날짜의 예약
        clock.set(T0.plusSeconds(2 * 86_400));
        Trigger today = trigger(); // 오늘 날짜의 예약
        LocalDate oldDay = day(T0);
        LocalDate newDay = day(T0.plusSeconds(2 * 86_400));
        assertThat(budget(oldDay)).containsExactly(1, 0);
        assertThat(budget(newDay)).containsExactly(1, 0);
        setCount(old.jobId(), 2);
        poison(old.commentId());

        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(status(old.jobId())).isEqualTo("FAILED");
        assertThat(budget(oldDay)).as("작업이 쥔 과거 날짜 해제").containsExactly(0, 0);
        assertThat(budget(newDay)).as("오늘 날짜 예산은 다른 작업의 예약 그대로").containsExactly(1, 0);
        assertThat(status(today.jobId())).isEqualTo("QUEUED");
        assertReservationInvariant();
    }

    @Test
    @DisplayName("예약이 없는 경로(QUEUED attempt≥1, RUNNING 만료)는 종결해도 예산 행에 접근하지 않는다 — 예산 행 락을 다른 세션이 쥐고 있어도 막히지 않는다")
    void noReservationPathsDoNotTouchBudgetRow() throws Exception {
        Trigger queued = trigger();
        Trigger running = trigger();
        // queued: attempt 1 인 QUEUED(재시도 대기)
        jdbc.sql("update ai_reply_jobs set attempt_count = 1, reserved_budget_date = null, claim_failure_count = 2 where id = :id").param("id", queued.jobId()).update();
        jdbc.sql("update ai_daily_budgets set reserved_calls = reserved_calls - 1, consumed_calls = consumed_calls + 1 where budget_date_utc = :d").param("d", day(T0)).update();
        // running: 만료된 RUNNING
        jdbc.sql("""
                update ai_reply_jobs set status = 'RUNNING', attempt_count = 1, reserved_budget_date = null, lease_until = :l, claim_failure_count = 2 where id = :id
                """).param("l", java.sql.Timestamp.from(T0.minusSeconds(5))).param("id", running.jobId()).update();
        jdbc.sql("update ai_daily_budgets set reserved_calls = reserved_calls - 1, consumed_calls = consumed_calls + 1 where budget_date_utc = :d").param("d", day(T0)).update();
        assertThat(budget(day(T0))).containsExactly(0, 2);

        try (RawSession h = session()) {
            lockBudget(h, day(T0));
            long t0 = System.nanoTime();
            assertThat(recorder.record(queued.jobId(), new ClaimSeen("QUEUED", 1, 2, null)).outcome()).isEqualTo(Outcome.TERMINATED);
            assertThat(recorder.record(running.jobId(), new ClaimSeen("RUNNING", 1, 2, null)).outcome()).isEqualTo(Outcome.TERMINATED);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).as("예산 락을 기다리지 않았다").isLessThan(1500);
            h.rollback();
        }
        verify(repo, never()).budgetRelease(any());
        assertThat(status(queued.jobId())).isEqualTo("FAILED");
        assertThat(status(running.jobId())).isEqualTo("FAILED");
        assertThat(job(running.jobId()).get("lease_until")).as("CHECK: FAILED 는 lease NULL").isNull();
        assertThat(budget(day(T0))).as("예산 불변").containsExactly(0, 2);
        assertReservationInvariant();
    }

    // ---- 해제 실패 → 전체 롤백 → 3a 보류 ----

    @Test
    @DisplayName("예산 해제 (c) 가 0행이면 트랜잭션 전체 롤백(작업 QUEUED·count·예약 날짜·예산 불변). handle() 경유로 3a 보류가 이어져 가시 시각만 +1시간, 서킷 비입력, 속도 상한 슬롯 미사용")
    void releaseZeroRowsRollsBackAndLinksToHold() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        jdbc.sql("update ai_daily_budgets set reserved_calls = 0 where budget_date_utc = :d").param("d", day(T0)).update(); // 예약이 어긋남
        poison(t.commentId());
        Map<String, Object> before = job(t.jobId());

        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);

        Map<String, Object> after = job(t.jobId());
        assertThat(after.get("status")).as("종결이 롤백됨").isEqualTo("QUEUED");
        assertThat(after.get("failure_code")).isNull();
        assertThat(count(t.jobId())).as("count 불변").isEqualTo(2);
        assertThat(after.get("reserved_budget_date")).as("예약 날짜 불변").isEqualTo(before.get("reserved_budget_date"));
        assertThat(budget(day(T0))).as("예산 임의 보정 없음").containsExactly(0, 0);
        assertThat(nextAttempt(t.jobId())).as("3a 보류: 가시 시각 +1시간").isEqualTo(T0.plusSeconds(3600));
        assertThat(recorder.terminationsInWindow()).isZero();
        assertThat(guard.breaker().consecutiveFailures()).isZero();
        assertThat(logged(Level.ERROR, "예산 해제 불일치")).isTrue();
        assertThat(logged(Level.ERROR, "count=2")).as("롤백된 종결 시도의 로그는 관찰한 기존 count(2)를 찍는다").isTrue();
        assertThat(logged(Level.ERROR, "count=3") || logged(Level.ERROR, "count=0")).as("증가한 count(3)나 0 으로 찍지 않는다").isFalse();
        clock.set(T0.plusSeconds(3599));
        assertThat(worker.runOnce()).as("보류 중에는 같은 작업이 다시 선택되지 않는다").isEqualTo(RunResult.IDLE);
    }

    // ---- 이중 종결 ----

    @Test
    @DisplayName("이중 종결: 같은 seen 으로 동시에 두 번 기록해도 한 번만 종결·해제된다(두 번째는 NOT_RECORDABLE). 다른 작업의 예약은 그대로")
    void doubleTerminationReleasesOnce() throws Exception {
        Trigger a = trigger();
        Trigger other = trigger(); // 같은 날짜의 다른 예약: 중복 해제되면 reserved 가 1 이 아니라 0 이 된다
        setCount(a.jobId(), 2);
        assertThat(budget(day(T0))).containsExactly(2, 0);
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, day(T0));

        CompletableFuture<ClaimFailureRecorder.Result> first = CompletableFuture.supplyAsync(() -> recorder.record(a.jobId(), seen));
        CompletableFuture<ClaimFailureRecorder.Result> second = CompletableFuture.supplyAsync(() -> recorder.record(a.jobId(), seen));
        List<Outcome> outcomes = List.of(first.get(20, TimeUnit.SECONDS).outcome(), second.get(20, TimeUnit.SECONDS).outcome());
        assertThat(outcomes).containsExactlyInAnyOrder(Outcome.TERMINATED, Outcome.NOT_RECORDABLE);
        assertThat(budget(day(T0))).as("예약은 정확히 한 번만 해제").containsExactly(1, 0);
        assertThat(status(other.jobId())).isEqualTo("QUEUED");
        assertThat(count(a.jobId())).as("count 도 한 번만 증가").isEqualTo(3);
        assertReservationInvariant();
        assertThat(recorder.terminationsInWindow()).isEqualTo(1);
    }

    // ---- 경합: 작업 행·claim·완료·복구·등록 ----

    @Test
    @DisplayName("작업 행 락 대기에서 난 55P03 은 LOCK_BUSY 다(예산 락 경합이 아니다): 지연도 하지 않고 작업 행·예산 불변")
    void jobRowLockContentionIsNotBudgetLockBusy() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, day(T0));
        Map<String, Object> before = job(t.jobId());
        try (RawSession h = session()) {
            lockJob(h, t.jobId());
            assertThat(shortLockRecorder(200).record(t.jobId(), seen).outcome()).isEqualTo(Outcome.LOCK_BUSY);
            h.rollback();
        }
        assertThat(job(t.jobId())).isEqualTo(before);
        assertThat(budget(day(T0))).containsExactly(1, 0);
    }

    @Test
    @DisplayName("다른 워커의 claim 이 먼저 커밋돼 세대가 바뀌었으면 종결하지 않는다(SUPERSEDED): 예약은 claim 이 해제했고 종결이 다시 해제하지 않는다")
    void supersededByCommittedClaim() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        ClaimSeen stale = new ClaimSeen("QUEUED", 0, 2, day(T0));
        claimOne(); // RUNNING attempt 1: 예약 −1, 소비 +1, count 0 으로 리셋
        assertThat(budget(day(T0))).containsExactly(0, 1);
        assertThat(recorder.record(t.jobId(), stale).outcome()).isEqualTo(Outcome.SUPERSEDED);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(budget(day(T0))).as("이중 해제 없음").containsExactly(0, 1);
        verify(repo, never()).budgetRelease(any());
    }

    @Test
    @DisplayName("claim 이 작업 행 락을 쥔 동안에는 LOCK_BUSY, 커밋된 뒤에는 SUPERSEDED. 완료된 작업(SUCCEEDED)은 NOT_RECORDABLE")
    void contendedWithClaimAndCompletion() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, day(T0));
        try (RawSession claimLike = session()) {
            lockJob(claimLike, t.jobId());
            assertThat(shortLockRecorder(200).record(t.jobId(), seen).outcome()).isEqualTo(Outcome.LOCK_BUSY);
            assertThat(claimLike.update("claim", "update ai_reply_jobs set status = 'RUNNING', attempt_count = 1, lease_until = now() + interval '90 seconds', reserved_budget_date = null, claim_failure_count = 0 where id = ?", t.jobId()).rows()).isEqualTo(1);
            assertThat(claimLike.update("budget", "update ai_daily_budgets set reserved_calls = reserved_calls - 1, consumed_calls = consumed_calls + 1 where budget_date_utc = ?", java.sql.Date.valueOf(day(T0))).rows()).isEqualTo(1);
            claimLike.commit();
        }
        assertThat(recorder.record(t.jobId(), seen).outcome()).isEqualTo(Outcome.SUPERSEDED);
        assertThat(budget(day(T0))).containsExactly(0, 1);

        assertThat(repo.completeSucceeded(t.jobId(), 1, "m", "p", List.of(), at(T0))).isEqualTo(1);
        assertThat(recorder.record(t.jobId(), new ClaimSeen("RUNNING", 1, 0, null)).outcome()).as("종료된 작업").isEqualTo(Outcome.NOT_RECORDABLE);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("RUNNING 종결 뒤에는 낡은 워커의 완료가 0행(fencing)이고 lease 복구 claim 도 선택하지 않는다")
    void runningTerminationFencesCompletionAndRecovery() throws Exception {
        Trigger t = trigger();
        claimOne(); // RUNNING attempt 1
        setCount(t.jobId(), 2);
        assertThat(recorder.record(t.jobId(), new ClaimSeen("RUNNING", 1, 2, null)).outcome()).isEqualTo(Outcome.TERMINATED);
        assertThat(repo.completeSucceeded(t.jobId(), 1, "m", "p", List.of(), at(T0))).as("낡은 워커의 완료는 0행").isZero();
        clock.set(T0.plusSeconds(1000));
        assertThat(claimer.claim()).as("lease 복구도 종결된 작업을 선택하지 않는다").isInstanceOf(ClaimResult.Empty.class);
        assertThat(status(t.jobId())).isEqualTo("FAILED");
        assertThat(budget(day(T0))).containsExactly(0, 1);
    }

    @Test
    @DisplayName("등록 트랜잭션이 예산 행 락을 쥔 동안 종결하면 TERMINATION_BUDGET_LOCK_BUSY(정상 경합): 전체 롤백, count·예약 불변. 락이 풀리면 종결된다")
    void registrationHoldingBudgetRowCausesBudgetLockBusy() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, day(T0));
        Map<String, Object> before = job(t.jobId());
        try (RawSession registration = session()) {
            assertThat(registration.update("reg", "update ai_daily_budgets set reserved_calls = reserved_calls + 1 where budget_date_utc = ?", java.sql.Date.valueOf(day(T0))).rows()).isEqualTo(1);
            long t0 = System.nanoTime();
            ClaimFailureRecorder.Result r = shortLockRecorder(300).record(t.jobId(), seen);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).as("lock_timeout 안에서 포기, 재시도 없음").isBetween(250L, 2000L);
            assertThat(r.outcome()).isEqualTo(Outcome.TERMINATION_BUDGET_LOCK_BUSY);
            registration.rollback();
        }
        assertThat(job(t.jobId())).as("종결 UPDATE 까지 롤백").isEqualTo(before);
        assertThat(budget(day(T0))).containsExactly(1, 0);
        assertThat(shortLockRecorder(300).record(t.jobId(), seen).outcome()).isEqualTo(Outcome.TERMINATED);
        assertReservationInvariant();
    }

    // ---- 예산 락 경합 지연(30초) ----

    @Test
    @DisplayName("worker 경유: 예산 행 락 경합이면 count 를 올리지 않고 가시 시각만 +30초(별도 tx). 지연 중 pick 이 건너뛰고 30초 뒤 다시 선택돼 종결된다. 서킷 비입력")
    void budgetLockBusyDelaysThirtySecondsThenTerminates() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        poison(t.commentId());
        Map<String, Object> before = job(t.jobId());
        try (RawSession registration = session()) {
            assertThat(registration.update("reg", "update ai_daily_budgets set reserved_calls = reserved_calls + 1 where budget_date_utc = ?", java.sql.Date.valueOf(day(T0))).rows()).isEqualTo(1);
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED); // 예산 락 대기 lock_timeout(2초) 뒤 55P03
            registration.rollback();
        }
        Map<String, Object> after = job(t.jobId());
        assertThat(nextAttempt(t.jobId())).as("가시 시각만 +30초").isEqualTo(T0.plusSeconds(30));
        assertThat(count(t.jobId())).as("count 불변").isEqualTo(2);
        assertThat(after.get("status")).isEqualTo("QUEUED");
        assertThat(after.get("reserved_budget_date")).isEqualTo(before.get("reserved_budget_date"));
        assertThat(after.get("attempt_count")).isEqualTo(before.get("attempt_count"));
        assertThat(budget(day(T0))).as("예산 불변").containsExactly(1, 0);
        assertThat(guard.breaker().consecutiveFailures()).as("예산 락 경합은 서킷 입력이 아니다").isZero();
        assertThat(logged(Level.INFO, "예산 락 경합으로 재선택 지연")).isTrue();
        assertThat(logged(Level.ERROR, "예산 락 경합")).as("정상 경합이라 ERROR 아님").isFalse();

        clock.set(T0.plusSeconds(29));
        assertThat(worker.runOnce()).as("지연 중에는 선택되지 않는다").isEqualTo(RunResult.IDLE);
        clock.set(T0.plusSeconds(31));
        assertThat(worker.runOnce()).as("30초 뒤 다시 선택").isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(status(t.jobId())).as("락이 풀렸으니 종결").isEqualTo("FAILED");
        assertThat(budget(day(T0))).containsExactly(0, 0);
    }

    @Test
    @DisplayName("지연은 seen 세대로 fencing 한다: 낡은 세대에는 SUPERSEDED 로 아무것도 쓰지 않고, 같은 세대에는 count·예약·예산을 건드리지 않고 가시 시각만 바꾼다")
    void delayFencesBySeenGeneration() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, day(T0));
        Map<String, Object> before = job(t.jobId());
        assertThat(recorder.delay(t.jobId(), new ClaimSeen("QUEUED", 1, 2, null)).outcome()).as("attempt 불일치").isEqualTo(Outcome.SUPERSEDED);
        assertThat(recorder.delay(t.jobId(), new ClaimSeen("QUEUED", 0, 1, day(T0))).outcome()).as("count 가 seen 보다 큼 = 이미 기록됨").isEqualTo(Outcome.ALREADY_RECORDED);
        assertThat(job(t.jobId())).as("낡은 세대에는 쓰지 않았다").isEqualTo(before);

        ClaimFailureRecorder.Result r = recorder.delay(t.jobId(), seen);
        assertThat(r.outcome()).isEqualTo(Outcome.BUDGET_LOCK_DELAYED);
        assertThat(r.backoffSeconds()).isEqualTo(30);
        Map<String, Object> row = job(t.jobId());
        assertThat(instant(row.get("next_attempt_at"))).isEqualTo(T0.plusSeconds(30));
        for (String col : List.of("status", "attempt_count", "claim_failure_count", "reserved_budget_date", "failure_code")) {
            assertThat(row.get(col)).as(col + " 불변").isEqualTo(before.get(col));
        }
        assertThat(budget(day(T0))).containsExactly(1, 0);
    }

    @Test
    @DisplayName("지연은 greatest: 3a 의 1시간 보류가 걸려 있으면 30초로 단축하지 않고, 반대로 30초 지연 뒤의 1시간 보류는 1시간으로 늘어난다")
    void delayNeverShortensHold() throws Exception {
        Trigger t = trigger();
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 0, day(T0));
        assertThat(recorder.hold(t.jobId(), seen).outcome()).isEqualTo(Outcome.HELD);
        assertThat(nextAttempt(t.jobId())).isEqualTo(T0.plusSeconds(3600));
        assertThat(recorder.delay(t.jobId(), seen).outcome()).isEqualTo(Outcome.BUDGET_LOCK_DELAYED);
        assertThat(nextAttempt(t.jobId())).as("1시간 보류를 단축하지 않는다").isEqualTo(T0.plusSeconds(3600));

        Trigger u = trigger();
        ClaimSeen seenU = new ClaimSeen("QUEUED", 0, 0, day(T0));
        assertThat(recorder.delay(u.jobId(), seenU).outcome()).isEqualTo(Outcome.BUDGET_LOCK_DELAYED);
        assertThat(nextAttempt(u.jobId())).isEqualTo(T0.plusSeconds(30));
        assertThat(recorder.hold(u.jobId(), seenU).outcome()).isEqualTo(Outcome.HELD);
        assertThat(nextAttempt(u.jobId())).isEqualTo(T0.plusSeconds(3600));
    }

    @Test
    @DisplayName("지연 트랜잭션의 DB 오류는 DELAY_FAILED(ERROR)·서킷 입력(5회 연속 open)이고 작업 행·count 는 그대로다. 락 아래 0행은 불변식 위반 ERROR 이며 서킷에 입력하지 않는다")
    void delayFailureFeedsCircuitZeroRowsDoesNot() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, day(T0));
        Map<String, Object> before = job(t.jobId());
        doThrow(new DataAccessResourceFailureException("x", new SQLException("r", "08006"))).when(repo).holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any());
        ClaimFailureRecorder.Result failed = recorder.delay(t.jobId(), seen);
        assertThat(failed.outcome()).isEqualTo(Outcome.DELAY_FAILED);
        assertThat(job(t.jobId())).isEqualTo(before);
        for (int i = 0; i < 5; i++) {
            guard.onDelayResult(t.jobId(), ClaimPhase.TRIGGER_READ, seen, failed);
        }
        assertThat(logged(Level.ERROR, "예산 락 경합 지연 트랜잭션 자체 실패")).isTrue();
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);

        guard.reset();
        org.mockito.Mockito.reset(repo);
        doReturn(0).when(repo).holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any());
        ClaimFailureRecorder.Result zero = recorder.delay(t.jobId(), seen);
        assertThat(zero.outcome()).isEqualTo(Outcome.UPDATE_ZERO_UNDER_LOCK);
        for (int i = 0; i < 6; i++) {
            guard.onDelayResult(t.jobId(), ClaimPhase.TRIGGER_READ, seen, zero);
        }
        assertThat(guard.breaker().consecutiveFailures()).isZero();
        assertThat(logged(Level.ERROR, "예산 락 경합 지연 이상 상태")).isTrue();
    }

    @Test
    @DisplayName("단계 표시 시험(실제 PostgreSQL): 예산 락 경합 한 번 뒤 작업 행 락 경합이 나도 LOCK_BUSY 로 구분된다 — 표시가 호출 사이에 남지 않는다")
    void markerDoesNotLeakAcrossCalls() throws Exception {
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        ClaimSeen seen = new ClaimSeen("QUEUED", 0, 2, day(T0));
        try (RawSession registration = session()) {
            assertThat(registration.update("reg", "update ai_daily_budgets set reserved_calls = reserved_calls + 1 where budget_date_utc = ?", java.sql.Date.valueOf(day(T0))).rows()).isEqualTo(1);
            assertThat(shortLockRecorder(200).record(t.jobId(), seen).outcome()).isEqualTo(Outcome.TERMINATION_BUDGET_LOCK_BUSY);
            registration.rollback();
        }
        try (RawSession h = session()) {
            lockJob(h, t.jobId());
            assertThat(shortLockRecorder(200).record(t.jobId(), seen).outcome()).isEqualTo(Outcome.LOCK_BUSY);
            h.rollback();
        }
    }

    // ---- 속도 상한: 실제 종결 5건 후 6번째 ----

    @Test
    @DisplayName("속도 상한(실제 PostgreSQL): 시그니처가 다른 오류로 6개 작업이 3회째에 도달하면 5개만 종결되고 6번째는 count 만 올라 QUEUED 로 남는다. 10분 뒤 다시 종결 대상")
    void sixthTerminationIsCapped() throws Exception {
        String[] states = {"22001", "22002", "22003", "22004", "22005", "22007"};
        Trigger[] jobs = new Trigger[6];
        for (int i = 0; i < 6; i++) {
            jobs[i] = trigger();
            setCount(jobs[i].jobId(), 2);
            doThrow(new DataIntegrityViolationException("x", new SQLException("r", states[i]))).when(repo).triggerStatus(eq(jobs[i].commentId()));
        }
        for (int i = 0; i < 6; i++) {
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
            clock.set(clock.instant().plusSeconds(1));
        }
        long failed = count("select count(*) from ai_reply_jobs where status = 'FAILED' and failure_code = 'CLAIM_FAILED'");
        assertThat(failed).as("상한 5건").isEqualTo(5);
        assertThat(recorder.terminationsInWindow()).isEqualTo(5);
        UUID capped = jobs[5].jobId();
        assertThat(status(capped)).isEqualTo("QUEUED");
        assertThat(count(capped)).as("종결 보류: count 는 올라 3 이상으로 남는다").isEqualTo(3);
        assertThat(job(capped).get("reserved_budget_date")).as("예약은 그대로").isNotNull();
        assertThat(logged(Level.ERROR, "종결 보류(인스턴스 속도 상한")).isTrue();
        assertReservationInvariant();

        clock.set(T0.plusSeconds(11 * 60));
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(status(capped)).as("창이 지나 슬롯이 풀리면 종결").isEqualTo("FAILED");
        assertReservationInvariant();
    }

    @Test
    @DisplayName("종결 UPDATE 문장 자체의 fencing: 낡은 세대(status·attempt·count 중 하나라도 다름)로 직접 호출하면 0행이고 행은 변하지 않는다. 세대가 맞으면 CHECK 를 통과해 1행")
    void terminateSqlItselfFencesStaleGenerations() throws Exception {
        Trigger t = trigger(); // QUEUED attempt 0 count 0, 예약 있음
        setCount(t.jobId(), 2);
        Map<String, Object> before = job(t.jobId());
        OffsetDateTime now = at(T0);
        assertThat(repo.terminateClaimFailed(t.jobId(), "RUNNING", 0, 2, now)).as("status 불일치").isZero();
        assertThat(repo.terminateClaimFailed(t.jobId(), "QUEUED", 1, 2, now)).as("attempt 불일치").isZero();
        assertThat(repo.terminateClaimFailed(t.jobId(), "QUEUED", 0, 1, now)).as("count 불일치").isZero();
        assertThat(job(t.jobId())).as("세 번 모두 행 불변").isEqualTo(before);
        assertThat(repo.terminateClaimFailed(t.jobId(), "QUEUED", 0, 2, now)).as("세대가 맞으면 1행(V2 CHECK 통과)").isEqualTo(1);
        Map<String, Object> row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("failure_code")).isEqualTo("CLAIM_FAILED");
        assertThat(((Number) row.get("claim_failure_count")).intValue()).isEqualTo(3);
        assertThat(row.get("reserved_budget_date")).isNull();
    }

    @Test
    @DisplayName("종결 설정이 켜져 있어도 BUDGET_INCONSISTENT 는 종결이 아니라 3a 보류로 처리된다(count 2 여도 종결하지 않음, 가시 시각만 +1시간, 속도 상한 슬롯 미사용)")
    void budgetInconsistentIsHeldNotTerminatedEvenWhenEnabled() throws Exception {
        assertThat(settings.terminalEnabled()).isTrue();
        Trigger t = trigger();
        setCount(t.jobId(), 2);
        jdbc.sql("update ai_daily_budgets set reserved_calls = 0 where budget_date_utc = :d").param("d", day(T0)).update(); // claim 의 (b) 가 0행이 된다
        Map<String, Object> before = job(t.jobId());

        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);

        Map<String, Object> after = job(t.jobId());
        assertThat(after.get("status")).as("종결하지 않는다").isEqualTo("QUEUED");
        assertThat(after.get("failure_code")).isNull();
        assertThat(count(t.jobId())).as("count 도 올리지 않는다").isEqualTo(2);
        assertThat(after.get("reserved_budget_date")).isEqualTo(before.get("reserved_budget_date"));
        assertThat(nextAttempt(t.jobId())).as("3a 보류: 가시 시각 +1시간").isEqualTo(T0.plusSeconds(3600));
        assertThat(budget(day(T0))).as("예산 임의 보정 없음").containsExactly(0, 0);
        assertThat(recorder.terminationsInWindow()).isZero();
        assertThat(logged(Level.WARN, "예산 정합성 문제로 작업 보류")).isTrue();
        verify(repo, never()).terminateClaimFailed(any(), any(), anyInt(), anyInt(), any());
    }

    @Test
    @DisplayName("속도 상한에 걸린 작업은 count 3 에서 다시 실패해도(count 4) 계속 종결 후보로 남고, 상한 창이 풀리면 count≥3 상태에서 종결된다(예약 해제·불변식 유지)")
    void cappedJobStaysTerminationCandidateWithCountAtLeastThree() throws Exception {
        Trigger[] jobs = new Trigger[6];
        for (int i = 0; i < 6; i++) {
            jobs[i] = trigger();
            setCount(jobs[i].jobId(), 2);
        }
        for (int i = 0; i < 5; i++) {
            assertThat(recorder.record(jobs[i].jobId(), new ClaimSeen("QUEUED", 0, 2, day(T0))).outcome()).isEqualTo(Outcome.TERMINATED);
        }
        UUID sixth = jobs[5].jobId();

        ClaimFailureRecorder.Result first = recorder.record(sixth, new ClaimSeen("QUEUED", 0, 2, day(T0)));
        assertThat(first.outcome()).isEqualTo(Outcome.TERMINATION_CAPPED);
        assertThat(count(sixth)).isEqualTo(3);
        assertThat(status(sixth)).isEqualTo("QUEUED");

        clock.set(T0.plusSeconds(301)); // 창(10분) 안: 아직 상한
        ClaimFailureRecorder.Result second = recorder.record(sixth, new ClaimSeen("QUEUED", 0, 3, day(T0)));
        assertThat(second.outcome()).as("count≥3 상태에서 다시 실패해도 종결이 아니라 상한에 다시 걸린다").isEqualTo(Outcome.TERMINATION_CAPPED);
        assertThat(count(sixth)).isEqualTo(4);
        assertThat(status(sixth)).isEqualTo("QUEUED");
        assertThat(job(sixth).get("reserved_budget_date")).as("예약은 그대로").isNotNull();
        assertReservationInvariant();

        clock.set(T0.plusSeconds(601)); // 첫 종결들이 창 밖으로
        ClaimFailureRecorder.Result third = recorder.record(sixth, new ClaimSeen("QUEUED", 0, 4, day(T0)));
        assertThat(third.outcome()).as("count≥3 이어도 종결 후보 → 상한이 풀리면 종결").isEqualTo(Outcome.TERMINATED);
        assertThat(third.newCount()).isEqualTo(5);
        assertThat(status(sixth)).isEqualTo("FAILED");
        assertThat(job(sixth).get("failure_code")).isEqualTo("CLAIM_FAILED");
        assertThat(job(sixth).get("reserved_budget_date")).isNull();
        assertThat(budget(day(T0))).as("여섯 작업 모두 해제").containsExactly(0, 0);
        assertReservationInvariant();
    }

    // ---- Transient 복귀의 count 초기화 ----

    @Test
    @DisplayName("Transient 로 QUEUED 에 돌아가는 분기에서만 claim_failure_count 를 0 으로 되돌린다. 시도 소진으로 FAILED 가 되는 분기는 count 를 유지한다")
    void transientRequeueResetsCountOnlyThere() throws Exception {
        Trigger a = trigger();
        claimOne(); // RUNNING attempt 1
        setCount(a.jobId(), 2);
        assertThat(repo.transientFailure(a.jobId(), 1, 2, at(T0.plusSeconds(30)), at(T0))).contains("QUEUED");
        assertThat(count(a.jobId())).as("QUEUED 복귀: 0 으로").isZero();

        Trigger b = trigger();
        jdbc.sql("update ai_reply_jobs set status = 'RUNNING', attempt_count = 2, reserved_budget_date = null, lease_until = :l, claim_failure_count = 2 where id = :id")
                .param("l", java.sql.Timestamp.from(T0.plusSeconds(60))).param("id", b.jobId()).update();
        jdbc.sql("update ai_daily_budgets set reserved_calls = reserved_calls - 1, consumed_calls = consumed_calls + 2 where budget_date_utc = :d").param("d", day(T0)).update();
        assertThat(repo.transientFailure(b.jobId(), 2, 2, at(T0.plusSeconds(30)), at(T0))).contains("FAILED");
        assertThat(count(b.jobId())).as("FAILED 분기는 count 유지").isEqualTo(2);
        assertThat(job(b.jobId()).get("failure_code")).isEqualTo("TRANSIENT_ERROR");
    }
}
