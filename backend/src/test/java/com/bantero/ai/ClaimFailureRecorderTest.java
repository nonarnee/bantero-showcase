package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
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
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** F4 2단계 기록 서비스의 단위 시험(DB 없음): R1 판정표, 재시도·55P03, 기록 대상 선택, 설정 꺼짐, 서킷 입력. SQL 자체는 PostgreSQL 시험이 다룬다. */
class ClaimFailureRecorderTest {

    private static final Instant T0 = Instant.parse("2026-11-11T12:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 11);
    private static final UUID JOB = UUID.randomUUID();
    private static final ClaimSeen QUEUED_0 = new ClaimSeen("QUEUED", 0, 0, TODAY);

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

    private ClaimFailureRecorder recorder(ClaimFailureRecordSettings s) {
        return new ClaimFailureRecorder(repo, tm, clock, s, guard);
    }

    private void db(String status, int attempt, int count, LocalDate reserved) {
        when(repo.lockForFailureRecord(JOB)).thenReturn(Optional.of(new LockedJob(status, attempt, count, reserved)));
    }

    private static ClaimFailure poison(ClaimSeen seen) {
        return new ClaimFailure(ClaimPhase.TRIGGER_READ, JOB, seen, new SQLException("r", "22001"));
    }

    // ---- R1 판정표 ----

    @Test
    @DisplayName("R1 판정: 정상 경합(SUPERSEDED·ALREADY_RECORDED·NOT_RECORDABLE)과 이상(ROW_MISSING·COUNT_REGRESSED·RESERVATION_MISMATCH)을 구분한다")
    void judgeTable() {
        assertThat(ClaimFailureRecorder.judge(Optional.empty(), QUEUED_0).outcome()).isEqualTo(Outcome.ROW_MISSING);
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("SUCCEEDED", 1, 0, null)), QUEUED_0).outcome()).isEqualTo(Outcome.NOT_RECORDABLE);
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("RUNNING", 1, 0, null)), QUEUED_0).outcome()).as("다른 워커가 claim 함").isEqualTo(Outcome.SUPERSEDED);
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("QUEUED", 1, 0, null)), QUEUED_0).outcome()).as("세대가 바뀜").isEqualTo(Outcome.SUPERSEDED);
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("QUEUED", 0, 1, TODAY)), QUEUED_0).outcome()).isEqualTo(Outcome.ALREADY_RECORDED);
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("QUEUED", 0, 0, TODAY)), new ClaimSeen("QUEUED", 0, 2, TODAY)).outcome())
                .as("같은 세대에서 count 가 줄 수 없다").isEqualTo(Outcome.COUNT_REGRESSED);
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("QUEUED", 0, 0, TODAY.minusDays(1))), QUEUED_0).outcome()).isEqualTo(Outcome.RESERVATION_MISMATCH);
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("QUEUED", 0, 0, TODAY)), QUEUED_0)).as("전부 일치하면 진행").isNull();
        assertThat(ClaimFailureRecorder.judge(Optional.of(new LockedJob("QUEUED", 1, 0, null)), new ClaimSeen("QUEUED", 1, 0, null))).as("null 예약 날짜끼리는 같다").isNull();
    }

    // ---- R2 와 backoff ----

    @Test
    @DisplayName("backoff: 첫 실패(count 0)는 1분, 이후(count ≥ 1)는 5분. 3회 이후에도 5분을 반복한다(종결 없음). R1 의 락 아래에서 한 번 계산한 시각 기준")
    void backoffByCount() {
        ArgumentCaptor<OffsetDateTime> until = ArgumentCaptor.forClass(OffsetDateTime.class);
        for (int[] c : new int[][] {{0, 60}, {1, 300}, {2, 300}, {9, 300}}) {
            org.mockito.Mockito.reset(repo);
            db("QUEUED", 0, c[0], TODAY);
            when(repo.recordClaimFailure(eq(JOB), eq("QUEUED"), eq(0), eq(c[0]), any(), any())).thenReturn(Optional.of(c[0] + 1));
            Result r = recorder(ClaimFailureRecordSettings.defaults(true)).record(JOB, new ClaimSeen("QUEUED", 0, c[0], TODAY));
            assertThat(r.outcome()).isEqualTo(Outcome.RECORDED);
            assertThat(r.newCount()).isEqualTo(c[0] + 1);
            assertThat(r.backoffSeconds()).isEqualTo(c[1]);
            verify(repo).recordClaimFailure(eq(JOB), eq("QUEUED"), eq(0), eq(c[0]), until.capture(), any());
            assertThat(until.getValue().toInstant()).isEqualTo(T0.plusSeconds(c[1]));
        }
    }

    @Test
    @DisplayName("행 락을 쥔 상태의 R2 가 0행이면 정상 경합이 아니라 불변식 위반(UPDATE_ZERO_UNDER_LOCK)")
    void zeroRowsUnderLockIsInvariantViolation() {
        db("QUEUED", 0, 0, TODAY);
        when(repo.recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.empty());
        assertThat(recorder(ClaimFailureRecordSettings.defaults(true)).record(JOB, QUEUED_0).outcome()).isEqualTo(Outcome.UPDATE_ZERO_UNDER_LOCK);
    }

    @Test
    @DisplayName("판정이 정상 경합·이상이면 R2 를 실행하지 않는다(작업 행을 쓰지 않는다)")
    void mismatchSkipsUpdate() {
        db("RUNNING", 1, 0, null);
        recorder(ClaimFailureRecordSettings.defaults(true)).record(JOB, QUEUED_0);
        verify(repo, never()).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
    }

    // ---- 락·재시도 ----

    @Test
    @DisplayName("55P03(lock_timeout 초과)은 정상 경합 LOCK_BUSY: 재시도하지 않고 서킷 입력이 아니다. lock_timeout 을 트랜잭션 로컬로 설정한다")
    void lockBusyIsNotRetried() {
        when(repo.lockForFailureRecord(JOB)).thenThrow(new CannotAcquireLockException("락", new SQLException("r", "55P03")));
        Result r = recorder(ClaimFailureRecordSettings.defaults(true)).record(JOB, QUEUED_0);
        assertThat(r.outcome()).isEqualTo(Outcome.LOCK_BUSY);
        verify(repo, times(1)).lockForFailureRecord(JOB);
        verify(repo).setLockTimeoutMs(2000);
        verify(repo).setStatementTimeoutMs(5000);
    }

    @Test
    @DisplayName("연결 계열 오류만 최대 2회 재시도(총 3회). 끝내 실패하면 RECORD_FAILED 에 예외 클래스·SQLState 만 담긴다")
    void connectionFailuresRetriedTwice() {
        when(repo.lockForFailureRecord(JOB)).thenThrow(new DataAccessResourceFailureException("연결 SENTINEL", new SQLException("r", "08006")));
        Result r = recorder(ClaimFailureRecordSettings.defaults(true)).record(JOB, QUEUED_0);
        assertThat(r.outcome()).isEqualTo(Outcome.RECORD_FAILED);
        assertThat(r.failedClass()).isEqualTo(DataAccessResourceFailureException.class.getName());
        assertThat(r.failedSqlState()).isEqualTo("08006");
        verify(repo, times(3)).lockForFailureRecord(JOB);
    }

    @Test
    @DisplayName("재시도 중 성공하면 RECORDED. 결정적 오류(SQLState 23·42 등)는 재시도하지 않는다")
    void retrySucceedsAndDeterministicFailureIsNotRetried() {
        when(repo.lockForFailureRecord(JOB)).thenThrow(new DataAccessResourceFailureException("x")).thenReturn(Optional.of(new LockedJob("QUEUED", 0, 0, TODAY)));
        when(repo.recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.of(1));
        assertThat(recorder(ClaimFailureRecordSettings.defaults(true)).record(JOB, QUEUED_0).outcome()).isEqualTo(Outcome.RECORDED);
        verify(repo, times(2)).lockForFailureRecord(JOB);

        org.mockito.Mockito.reset(repo);
        when(repo.lockForFailureRecord(JOB)).thenThrow(new RuntimeException(new SQLException("r", "23514")));
        Result r = recorder(ClaimFailureRecordSettings.defaults(true)).record(JOB, QUEUED_0);
        assertThat(r.outcome()).isEqualTo(Outcome.RECORD_FAILED);
        verify(repo, times(1)).lockForFailureRecord(JOB);
    }

    @Test
    @DisplayName("재시도 합계 데드라인(System.nanoTime)이 지났으면 연결 오류여도 재시도하지 않는다")
    void deadlineStopsRetries() {
        when(repo.lockForFailureRecord(JOB)).thenThrow(new DataAccessResourceFailureException("x"));
        ClaimFailureRecordSettings noTime = new ClaimFailureRecordSettings(true, 2000, 5000, 2, 0, 60, 300);
        assertThat(recorder(noTime).record(JOB, QUEUED_0).outcome()).isEqualTo(Outcome.RECORD_FAILED);
        verify(repo, times(1)).lockForFailureRecord(JOB);
    }

    // ---- 기록 대상 선택 ----

    @Test
    @DisplayName("귀속 가능한 작업별 오류(JOB_SPECIFIC)이고 세대를 확인할 수 있을 때만 기록한다")
    void recordsAttributableFailureWithSeen() {
        db("QUEUED", 0, 0, TODAY);
        when(repo.recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.of(1));
        recorder(ClaimFailureRecordSettings.defaults(true)).handle(poison(QUEUED_0));
        verify(repo).recordClaimFailure(eq(JOB), eq("QUEUED"), eq(0), eq(0), any(), any());
    }

    @Test
    @DisplayName("INVARIANT·시스템·식별 불가·COMMIT 불명 오류는 작업별 backoff 대상이 아니다(기존 정합성 경고 정책 유지). 작업 행을 읽거나 쓰지 않는다")
    void doesNotRecordOtherKinds() {
        ClaimFailureRecorder rec = recorder(ClaimFailureRecordSettings.defaults(true));
        rec.handle(new ClaimFailure(ClaimPhase.JOB_UPDATE, JOB, QUEUED_0, new ClaimInvariantException("0행")));
        rec.handle(new ClaimFailure(ClaimPhase.MAP, JOB, QUEUED_0, new SQLException("r", "08006")));
        rec.handle(new ClaimFailure(ClaimPhase.PICK, null, null, new SQLException("r", "22001")));
        rec.handle(new ClaimFailure(ClaimPhase.COMMIT, JOB, QUEUED_0, new RuntimeException()));
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("BUDGET_INCONSISTENT 는 count 를 올리는 작업별 기록 대상이 아니다(F4 3a: 보류로 처리, 보류는 BudgetInconsistentHoldUnitTest 가 다룬다)")
    void budgetInconsistentIsNotCountedAsPerJobFailure() {
        ClaimFailureRecorder rec = recorder(ClaimFailureRecordSettings.defaults(true));
        rec.handle(new ClaimFailure(ClaimPhase.BUDGET_B, JOB, QUEUED_0, new ClaimInvariantException("0행")));
        rec.handle(new ClaimFailure(ClaimPhase.BUDGET_D, JOB, QUEUED_0, new SQLException("r", "23514")));
        verify(repo, never()).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("MAP 실패에서 세대(seen)를 알 수 없으면 현재 행이 pick 가능해도 횟수를 올리지 않는다(진단·서킷 경로만)")
    void noSeenSkipsRecording() {
        db("QUEUED", 0, 0, TODAY);
        recorder(ClaimFailureRecordSettings.defaults(true)).handle(new ClaimFailure(ClaimPhase.MAP, JOB, null, new NullPointerException()));
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("seen 의 status 가 QUEUED·RUNNING 이 아니면 기록하지 않는다(방어)")
    void unrecordableSeenStatus() {
        recorder(ClaimFailureRecordSettings.defaults(true)).handle(poison(new ClaimSeen("SUCCEEDED", 1, 0, null)));
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("설정이 꺼지면 1단계 동작: 분류·로그·서킷(가드)만 하고 작업 행을 읽거나 쓰지 않는다")
    void disabledIsStageOneBehavior() {
        ClaimFailureRecorder rec = recorder(ClaimFailureRecordSettings.defaults(false));
        for (int i = 0; i < 3; i++) {
            rec.handle(poison(QUEUED_0));
        }
        verifyNoInteractions(repo);
        // 가드는 그대로 동작한다: 시스템 오류 5회 연속이면 서킷이 열린다
        for (int i = 0; i < 5; i++) {
            rec.handle(new ClaimFailure(ClaimPhase.PICK, null, null, new SQLException("r", "08006")));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
    }

    // ---- 시스템 결함 의심 가드와 서킷 입력 ----

    @Test
    @DisplayName("서킷이 열려 있으면 작업별 실패를 기록하지 않는다. 닫힌 직후 확산 창(10분) 안에서도 건너뛰고 창이 지나면 다시 기록한다")
    void skipsWhileCircuitOpenOrRecentlySuspected() {
        ClaimFailureRecorder rec = recorder(ClaimFailureRecordSettings.defaults(true));
        for (int i = 0; i < 5; i++) {
            guard.onClaimFailure(new ClaimFailure(ClaimPhase.PICK, null, new SQLException("r", "08006")));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        rec.handle(poison(QUEUED_0));
        verifyNoInteractions(repo);

        guard.onClaimSuccess(); // 닫힘
        rec.handle(poison(QUEUED_0));
        verifyNoInteractions(repo);

        clock.set(T0.plusSeconds(601));
        db("QUEUED", 0, 0, TODAY);
        when(repo.recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.of(1));
        rec.handle(poison(QUEUED_0));
        verify(repo).recordClaimFailure(eq(JOB), eq("QUEUED"), eq(0), eq(0), any(), any());
    }

    @Test
    @DisplayName("순서 독립: 확산이 승격되는 바로 그 실패는 기록하지 않고, 승격 전의 두 실패는 이미 기록돼 있다(2단계 backoff 는 종결이 아니라 지연일 뿐이라 감수)")
    void spreadPromotionOrdering() {
        db("QUEUED", 0, 0, TODAY);
        when(repo.lockForFailureRecord(any())).thenAnswer(i -> Optional.of(new LockedJob("QUEUED", 0, 0, TODAY)));
        when(repo.recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.of(1));
        ClaimFailureRecorder rec = recorder(ClaimFailureRecordSettings.defaults(true));
        for (int i = 0; i < 3; i++) {
            rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, UUID.randomUUID(), QUEUED_0, new SQLException("r", "22001")));
        }
        verify(repo, times(2)).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, UUID.randomUUID(), QUEUED_0, new SQLException("r", "22001")));
        verify(repo, times(2)).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("기록 트랜잭션 자체 실패는 서킷 입력이며 성공 보고를 하지 않는다: 연속 5회면 서킷이 열린다. 정상 경합·이상 상태는 서킷에 입력하지 않는다")
    void recordFailureFeedsCircuit() {
        when(repo.lockForFailureRecord(any())).thenThrow(new RuntimeException(new SQLException("r", "23514")));
        ClaimFailureRecorder rec = recorder(ClaimFailureRecordSettings.defaults(true));
        String[] states = {"22001", "22003", "22P02", "23502", "23503"}; // 시그니처를 달리해 확산 검출과 섞이지 않게 한다
        for (int i = 0; i < 4; i++) {
            rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, UUID.randomUUID(), QUEUED_0, new SQLException("r", states[i])));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
        assertThat(guard.breaker().consecutiveFailures()).isEqualTo(4);
        rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, UUID.randomUUID(), QUEUED_0, new SQLException("r", states[4])));
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);

        guard.reset();
        org.mockito.Mockito.reset(repo);
        when(repo.lockForFailureRecord(any())).thenReturn(Optional.empty()); // ROW_MISSING(이상)
        for (int i = 0; i < 10; i++) {
            recorder(ClaimFailureRecordSettings.defaults(true)).handle(poison(QUEUED_0));
        }
        assertThat(guard.breaker().state()).as("이상·정상 경합은 서킷 비입력").isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("설정: 기본 true, false 는 1단계 동작, 그 밖의 값은 부팅 거절")
    void settings() {
        org.springframework.mock.env.MockEnvironment env = new org.springframework.mock.env.MockEnvironment();
        assertThat(ClaimFailureRecordSettings.from(env).enabled()).isTrue();
        env.setProperty("bantero.ai.worker.claim-failure-record.enabled", " false ");
        assertThat(ClaimFailureRecordSettings.from(env).enabled()).isFalse();
        env.setProperty("bantero.ai.worker.claim-failure-record.enabled", "yes");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ClaimFailureRecordSettings.from(env))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("claim-failure-record.enabled");
        ClaimFailureRecordSettings d = ClaimFailureRecordSettings.defaults(true);
        assertThat(d.lockTimeoutMs()).isEqualTo(2000);
        assertThat(d.statementTimeoutMs()).as("lock_timeout 보다 커야 락 대기 초과가 LOCK_BUSY 가 된다").isEqualTo(5000);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ClaimFailureRecordSettings(true, 2000, 2000, 2, 5000, 60, 300)).isInstanceOf(IllegalArgumentException.class);
        assertThat(d.maxRetries()).isEqualTo(2);
        assertThat(d.retryDeadlineMs()).isEqualTo(5000);
        assertThat(d.firstBackoffSeconds()).isEqualTo(60);
        assertThat(d.repeatBackoffSeconds()).isEqualTo(300);
    }
}
