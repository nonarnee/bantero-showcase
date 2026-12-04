package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bantero.ai.AiWorkerRepository.LockedJob;
import com.bantero.ai.ClaimFailureRecorder.Outcome;
import com.bantero.ai.ClaimFailureRecorder.Result;
import com.bantero.ai.WorkerCircuitBreaker.State;
import com.bantero.support.MutableClock;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * F4 3a(B 보류) 서비스 단위 시험(DB 없음): 라우팅, R1 판정, 보류 결과 구분(보류 성공·정상 경합·fencing 실패·락 경합·불변식 위반·DB 오류), 서킷 입력, 설정 꺼짐.
 * 보류 SQL 자체와 pick 이 보류 시각을 지키는지는 PostgreSQL 시험({@link AiWorkerBudgetHoldTest})이 다룬다.
 */
class BudgetInconsistentHoldUnitTest {

    private static final Instant T0 = Instant.parse("2026-11-14T12:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 14);
    private static final UUID JOB = UUID.randomUUID();
    private static final ClaimSeen QUEUED_0 = new ClaimSeen("QUEUED", 0, 0, TODAY);
    private static final ClaimSeen RUNNING_1 = new ClaimSeen("RUNNING", 1, 0, null);

    private AiWorkerRepository repo;
    private MutableClock clock;
    private ClaimFailureGuard guard;
    private PlatformTransactionManager tm;

    @BeforeEach
    void setUp() {
        repo = mock(AiWorkerRepository.class);
        tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        clock = new MutableClock(T0);
        guard = new ClaimFailureGuard(CircuitSettings.defaults(true), clock, () -> { }, () -> 0.0);
    }

    private ClaimFailureRecorder recorder() {
        return new ClaimFailureRecorder(repo, tm, clock, ClaimFailureRecordSettings.defaults(true), guard);
    }

    private void db(String status, int attempt, int count, LocalDate reserved) {
        when(repo.lockForFailureRecord(JOB)).thenReturn(Optional.of(new LockedJob(status, attempt, count, reserved)));
    }

    private static ClaimFailure budgetInconsistent(UUID job, ClaimSeen seen) {
        return new ClaimFailure(ClaimPhase.BUDGET_B, job, seen, new ClaimInvariantException("0행"));
    }

    private static OffsetDateTime at(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    @Test
    @DisplayName("BUDGET_INCONSISTENT 는 작업별 실패 기록(count+1)이 아니라 보류로 간다: 가시 시각을 +1시간으로 미루고 count 를 올리지 않는다. 보류 성공은 서킷 입력이 아니다")
    void routesToHoldNotRecord() {
        db("QUEUED", 0, 0, TODAY);
        when(repo.holdVisibleTime(eq(JOB), eq("QUEUED"), eq(0), eq(0), any(), any())).thenReturn(1);
        recorder().handle(budgetInconsistent(JOB, QUEUED_0));
        verify(repo).holdVisibleTime(JOB, "QUEUED", 0, 0, at(T0.plusSeconds(3600)), at(T0));
        verify(repo, never()).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
        assertThat(guard.breaker().consecutiveFailures()).as("보류 성공은 서킷에 아무것도 입력하지 않는다").isZero();
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("RUNNING 도 같은 보류 문장에 RUNNING seen 으로 간다(lease_until 쪽은 SQL 이 status 로 분기)")
    void runningSeenIsPassedThrough() {
        db("RUNNING", 1, 0, null);
        when(repo.holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(1);
        Result r = recorder().hold(JOB, RUNNING_1);
        assertThat(r.outcome()).isEqualTo(Outcome.HELD);
        assertThat(r.backoffSeconds()).isEqualTo(3600);
        verify(repo).holdVisibleTime(eq(JOB), eq("RUNNING"), eq(1), eq(0), eq(at(T0.plusSeconds(3600))), any());
    }

    @Test
    @DisplayName("fencing 실패·정상 경합·이상 상태는 보류 UPDATE 를 실행하지 않고 R1 판정으로 구분된다(서킷 비입력)")
    void fencingAndAnomaliesNeverUpdate() {
        record Case(Optional<LockedJob> row, ClaimSeen seen, Outcome expected) {}
        for (Case c : new Case[] {
                new Case(Optional.empty(), QUEUED_0, Outcome.ROW_MISSING),
                new Case(Optional.of(new LockedJob("SUCCEEDED", 1, 0, null)), QUEUED_0, Outcome.NOT_RECORDABLE),
                new Case(Optional.of(new LockedJob("RUNNING", 1, 0, null)), QUEUED_0, Outcome.SUPERSEDED), // 다른 워커가 claim 함
                new Case(Optional.of(new LockedJob("QUEUED", 1, 0, null)), QUEUED_0, Outcome.SUPERSEDED), // 세대가 바뀜
                new Case(Optional.of(new LockedJob("QUEUED", 0, 1, TODAY)), QUEUED_0, Outcome.ALREADY_RECORDED), // 그 사이 실패 기록으로 시각이 이미 밀림
                new Case(Optional.of(new LockedJob("QUEUED", 0, 0, TODAY)), new ClaimSeen("QUEUED", 0, 2, TODAY), Outcome.COUNT_REGRESSED),
                new Case(Optional.of(new LockedJob("QUEUED", 0, 0, TODAY.minusDays(1))), QUEUED_0, Outcome.RESERVATION_MISMATCH)}) {
            org.mockito.Mockito.reset(repo);
            when(repo.lockForFailureRecord(JOB)).thenReturn(c.row());
            assertThat(recorder().hold(JOB, c.seen()).outcome()).isEqualTo(c.expected());
            verify(repo, never()).holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any());
        }
        assertThat(guard.breaker().consecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("락 아래에서 보류 UPDATE 가 0행이면 불변식 위반(UPDATE_ZERO_UNDER_LOCK): 서킷 비입력, ERROR 신호")
    void zeroRowsUnderLockIsInvariantViolation() {
        db("QUEUED", 0, 0, TODAY);
        when(repo.holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(0);
        recorder().handle(budgetInconsistent(JOB, QUEUED_0));
        assertThat(recorder().hold(JOB, QUEUED_0).outcome()).isEqualTo(Outcome.UPDATE_ZERO_UNDER_LOCK);
        assertThat(guard.breaker().consecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("55P03(락 대기 초과)은 정상 경합 LOCK_BUSY: 재시도하지 않고 서킷에 입력하지 않는다")
    void lockBusy() {
        when(repo.lockForFailureRecord(JOB)).thenThrow(new CannotAcquireLockException("x", new SQLException("r", "55P03")));
        Result r = recorder().hold(JOB, QUEUED_0);
        assertThat(r.outcome()).isEqualTo(Outcome.LOCK_BUSY);
        verify(repo, times(1)).lockForFailureRecord(JOB);
        recorder().handle(budgetInconsistent(JOB, QUEUED_0));
        assertThat(guard.breaker().consecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("DB 오류(연결 계열)는 최대 2회 재시도 뒤 HOLD_FAILED(예외 클래스·SQLState 만 담음)이고 서킷에 입력된다. 5회 연속이면 서킷이 열린다")
    void holdFailureFeedsCircuit() {
        when(repo.lockForFailureRecord(any())).thenThrow(new DataAccessResourceFailureException("x", new SQLException("r", "08006")));
        Result r = recorder().hold(JOB, QUEUED_0);
        assertThat(r.outcome()).isEqualTo(Outcome.HOLD_FAILED);
        assertThat(r.failedSqlState()).isEqualTo("08006");
        assertThat(r.failedClass()).contains("DataAccessResourceFailureException");
        verify(repo, times(3)).lockForFailureRecord(any()); // 최초 + 재시도 2회

        ClaimFailureRecorder rec = recorder();
        for (int i = 0; i < 4; i++) {
            rec.handle(budgetInconsistent(UUID.randomUUID(), QUEUED_0));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
        assertThat(guard.breaker().consecutiveFailures()).isEqualTo(4);
        rec.handle(budgetInconsistent(UUID.randomUUID(), QUEUED_0));
        assertThat(guard.breaker().state()).as("보류 실패 5회 연속 → 서킷 open").isEqualTo(State.OPEN);
    }

    @Test
    @DisplayName("서킷이 열려 있어도 보류는 실행된다(작업별 실패 기록은 건너뛰지만 보류는 시각만 미루는 보수적 쓰기이고 BUDGET_INCONSISTENT 는 시스템 결함 분류가 아니다)")
    void holdRunsWhileCircuitOpen() {
        for (int i = 0; i < 5; i++) {
            guard.onClaimFailure(new ClaimFailure(ClaimPhase.PICK, null, new SQLException("r", "08006")));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        db("QUEUED", 0, 0, TODAY);
        when(repo.holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(1);
        recorder().handle(budgetInconsistent(JOB, QUEUED_0));
        verify(repo).holdVisibleTime(eq(JOB), eq("QUEUED"), eq(0), eq(0), any(), any());
    }

    @Test
    @DisplayName("세대를 알 수 없거나(seen 없음·QUEUED/RUNNING 아님) jobId 가 없으면 보류하지 않는다. 설정이 꺼지면(1단계 동작) 작업 행을 읽거나 쓰지 않는다")
    void skippedWithoutSeenOrWhenDisabled() {
        ClaimFailureRecorder rec = recorder();
        rec.handle(budgetInconsistent(JOB, null));
        rec.handle(budgetInconsistent(JOB, new ClaimSeen("SUCCEEDED", 1, 0, null)));
        rec.handle(budgetInconsistent(null, QUEUED_0));
        verifyNoInteractions(repo);
        new ClaimFailureRecorder(repo, tm, clock, ClaimFailureRecordSettings.defaults(false), guard).handle(budgetInconsistent(JOB, QUEUED_0));
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("다른 분류(작업별 오류·불변식 위반)는 보류로 가지 않는다: 보류 SQL 은 BUDGET_INCONSISTENT 에서만 실행된다")
    void otherKindsDoNotHold() {
        db("QUEUED", 0, 0, TODAY);
        when(repo.recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.of(1));
        recorder().handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, JOB, QUEUED_0, new SQLException("r", "22001")));
        recorder().handle(new ClaimFailure(ClaimPhase.JOB_UPDATE, JOB, QUEUED_0, new ClaimInvariantException("0행")));
        verify(repo, never()).holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any());
    }
}
