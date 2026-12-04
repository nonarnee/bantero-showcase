package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * F4 3b(종결·예산 락 경합 지연) 서비스 단위 시험(DB 없음): 설정 기본값, 종결 분기 조건, 속도 상한(5건/10분, 커밋된 종결만), 단계 표시(시도마다 초기화),
 * 지연 결과 구분과 서킷 입력, 보호 장치 순서. 종결 SQL 자체·락·CHECK 는 PostgreSQL 시험({@link AiWorkerClaimFailureTerminalTest})이 다룬다.
 */
class ClaimFailureTerminalUnitTest {

    private static final Instant T0 = Instant.parse("2026-11-16T12:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 16);
    private static final UUID JOB = UUID.randomUUID();
    private static final ClaimSeen QUEUED_0_C2 = new ClaimSeen("QUEUED", 0, 2, TODAY);

    private AiWorkerRepository repo;
    private MutableClock clock;
    private ClaimFailureGuard guard;
    private PlatformTransactionManager tm;

    @BeforeEach
    void setUp() {
        repo = mock(AiWorkerRepository.class);
        tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus()); // 매 트랜잭션마다 새 상태(rollbackOnly 가 새지 않게)
        clock = new MutableClock(T0);
        guard = new ClaimFailureGuard(CircuitSettings.defaults(true), clock, () -> { }, () -> 0.0);
    }

    private ClaimFailureRecorder recorder(boolean terminal) {
        return new ClaimFailureRecorder(repo, tm, clock, ClaimFailureRecordSettings.defaults(true).withTerminal(terminal), guard);
    }

    private void db(UUID job, String status, int attempt, int count, LocalDate reserved) {
        when(repo.lockForFailureRecord(job)).thenReturn(Optional.of(new LockedJob(status, attempt, count, reserved)));
    }

    private static ClaimFailure poison(UUID job, ClaimSeen seen) {
        return new ClaimFailure(ClaimPhase.TRIGGER_READ, job, seen, new SQLException("r", "22001"));
    }

    private static OffsetDateTime at(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private static SQLException lockTimeout() {
        return new SQLException("lock timeout", "55P03");
    }

    // ---- 설정 ----

    @Test
    @DisplayName("종결 설정 기본값은 false 다. 엄격한 true/false 만 받고, record 가 꺼져 있으면 terminal=true 를 거절한다")
    void terminalDefaultsToFalseAndIsStrict() {
        assertThat(ClaimFailureRecordSettings.defaults(true).terminalEnabled()).as("기본 false").isFalse();
        assertThat(new ClaimFailureRecordSettings(true, 2000, 5000, 2, 5000, 60, 300).terminalEnabled()).as("기존 7인자 생성자도 false").isFalse();
        MockEnvironment env = new MockEnvironment();
        assertThat(ClaimFailureRecordSettings.from(env).terminalEnabled()).isFalse();
        env.setProperty("bantero.ai.worker.claim-failure-terminal.enabled", "true");
        assertThat(ClaimFailureRecordSettings.from(env).terminalEnabled()).isTrue();
        env.setProperty("bantero.ai.worker.claim-failure-terminal.enabled", " false ");
        assertThat(ClaimFailureRecordSettings.from(env).terminalEnabled()).isFalse();
        env.setProperty("bantero.ai.worker.claim-failure-terminal.enabled", "yes");
        assertThatThrownBy(() -> ClaimFailureRecordSettings.from(env)).isInstanceOf(IllegalStateException.class);
        env.setProperty("bantero.ai.worker.claim-failure-terminal.enabled", "true");
        env.setProperty("bantero.ai.worker.claim-failure-record.enabled", "false");
        assertThatThrownBy(() -> ClaimFailureRecordSettings.from(env)).as("기록이 꺼진 채 종결만 켤 수 없다").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ClaimFailureRecordSettings(false, 2000, 5000, 2, 5000, 60, 300, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ClaimFailureRecordSettings.defaults(true).delaySeconds()).as("지연 30초는 상수").isEqualTo(30);
    }

    // ---- 종결 분기 ----

    @Test
    @DisplayName("종결이 꺼져 있으면 count 가 3 이상이어도 종결하지 않고 비종결 기록(5분 반복)만 한다 — 2단계 동작 그대로")
    void disabledNeverTerminates() {
        db(JOB, "QUEUED", 0, 7, TODAY);
        when(repo.recordClaimFailure(eq(JOB), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.of(8));
        Result r = recorder(false).record(JOB, new ClaimSeen("QUEUED", 0, 7, TODAY));
        assertThat(r.outcome()).isEqualTo(Outcome.RECORDED);
        verify(repo, never()).terminateClaimFailed(any(), any(), anyInt(), anyInt(), any());
        verify(repo, never()).budgetRelease(any());
    }

    @Test
    @DisplayName("3회째(count 2→3)부터만 종결한다. count 0·1 은 비종결 기록이고 종결 UPDATE 도 예산 해제도 호출하지 않는다")
    void terminatesOnlyFromThirdFailure() {
        for (int c : new int[] {0, 1}) {
            org.mockito.Mockito.reset(repo);
            db(JOB, "QUEUED", 0, c, TODAY);
            when(repo.recordClaimFailure(eq(JOB), any(), anyInt(), eq(c), any(), any())).thenReturn(Optional.of(c + 1));
            assertThat(recorder(true).record(JOB, new ClaimSeen("QUEUED", 0, c, TODAY)).outcome()).isEqualTo(Outcome.RECORDED);
            verify(repo, never()).terminateClaimFailed(any(), any(), anyInt(), anyInt(), any());
        }
        org.mockito.Mockito.reset(repo);
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(eq(JOB), eq("QUEUED"), eq(0), eq(2), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenReturn(1);
        Result r = recorder(true).record(JOB, QUEUED_0_C2);
        assertThat(r.outcome()).isEqualTo(Outcome.TERMINATED);
        assertThat(r.newCount()).isEqualTo(3);
        verify(repo, never()).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
        org.mockito.ArgumentCaptor<org.springframework.transaction.TransactionStatus> st = org.mockito.ArgumentCaptor.forClass(org.springframework.transaction.TransactionStatus.class);
        verify(tm, org.mockito.Mockito.atLeastOnce()).commit(st.capture());
        assertThat(st.getValue().isRollbackOnly()).as("정상 종결은 롤백 표시가 없다").isFalse();
    }

    @Test
    @DisplayName("예약 해제는 작업이 쥔 날짜(과거일 수 있음)로 한다. 오늘 날짜가 아니다")
    void releasesTheDateTheJobHolds() {
        LocalDate past = TODAY.minusDays(3);
        db(JOB, "QUEUED", 0, 2, past);
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(past)).thenReturn(1);
        assertThat(recorder(true).record(JOB, new ClaimSeen("QUEUED", 0, 2, past)).outcome()).isEqualTo(Outcome.TERMINATED);
        verify(repo).budgetRelease(past);
        verify(repo, never()).budgetRelease(TODAY);
    }

    @Test
    @DisplayName("QUEUED attempt≥1 과 RUNNING 은 예약이 없어 예산 행에 접근하지 않고 종결한다")
    void noBudgetAccessWithoutReservation() {
        for (ClaimSeen seen : new ClaimSeen[] {new ClaimSeen("QUEUED", 1, 2, null), new ClaimSeen("RUNNING", 1, 2, null)}) {
            org.mockito.Mockito.reset(repo);
            db(JOB, seen.status(), seen.attemptCount(), 2, null);
            when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
            assertThat(recorder(true).record(JOB, seen).outcome()).isEqualTo(Outcome.TERMINATED);
            verify(repo, never()).budgetRelease(any());
        }
    }

    @Test
    @DisplayName("종결 UPDATE 가 락 아래에서 0행이면 불변식 위반(UPDATE_ZERO_UNDER_LOCK)이고 예산에 접근하지 않으며 속도 상한 슬롯을 쓰지 않는다")
    void zeroRowsTerminateDoesNotTouchBudget() {
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(0);
        ClaimFailureRecorder rec = recorder(true);
        assertThat(rec.record(JOB, QUEUED_0_C2).outcome()).isEqualTo(Outcome.UPDATE_ZERO_UNDER_LOCK);
        verify(repo, never()).budgetRelease(any());
        assertThat(rec.terminationsInWindow()).isZero();
    }

    @Test
    @DisplayName("예산 해제 (c) 가 0행이면 트랜잭션 전체를 롤백한다(커밋하지 않음). 결과는 TERMINATION_BUDGET_MISMATCH 이고 속도 상한 슬롯을 쓰지 않는다")
    void budgetReleaseZeroRollsBackEverything() {
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenReturn(0);
        ClaimFailureRecorder rec = recorder(true);
        assertThat(rec.record(JOB, QUEUED_0_C2).outcome()).isEqualTo(Outcome.TERMINATION_BUDGET_MISMATCH);
        org.mockito.ArgumentCaptor<org.springframework.transaction.TransactionStatus> st = org.mockito.ArgumentCaptor.forClass(org.springframework.transaction.TransactionStatus.class);
        verify(tm).commit(st.capture()); // TransactionTemplate 은 항상 commit(status)를 부르고, 트랜잭션 관리자가 rollbackOnly 면 롤백한다
        assertThat(st.getValue().isRollbackOnly()).as("setRollbackOnly: 작업 UPDATE 까지 되돌린다").isTrue();
        assertThat(rec.terminationsInWindow()).isZero();
    }

    @Test
    @DisplayName("handle(): 종결의 예산 해제 불일치(전체 롤백)는 3a B 보류로 이어진다 — 가시 시각만 +1시간, count 불변, 서킷 비입력")
    void mismatchLinksToThreeAHold() {
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenReturn(0);
        when(repo.holdVisibleTime(eq(JOB), eq("QUEUED"), eq(0), eq(2), any(), any())).thenReturn(1);
        recorder(true).handle(poison(JOB, QUEUED_0_C2));
        verify(repo).holdVisibleTime(JOB, "QUEUED", 0, 2, at(T0.plusSeconds(3600)), at(T0));
        assertThat(guard.breaker().consecutiveFailures()).isZero();
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
    }

    // ---- 속도 상한 ----

    private void terminateOk(UUID job) {
        db(job, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(eq(job), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenReturn(1);
    }

    @Test
    @DisplayName("속도 상한: 인스턴스당 10분에 5건. 6번째는 종결하지 않고 비종결 기록(count+1, 5분)만 한다(TERMINATION_CAPPED). 10분이 지나면 다시 종결한다")
    void rateCapFiveInTenMinutes() {
        ClaimFailureRecorder rec = recorder(true);
        for (int i = 0; i < 5; i++) {
            UUID job = UUID.randomUUID();
            terminateOk(job);
            assertThat(rec.record(job, QUEUED_0_C2).outcome()).as("종결 " + (i + 1)).isEqualTo(Outcome.TERMINATED);
            clock.set(clock.instant().plusSeconds(10));
        }
        assertThat(rec.terminationsInWindow()).isEqualTo(5);

        UUID sixth = UUID.randomUUID();
        db(sixth, "QUEUED", 0, 2, TODAY);
        when(repo.recordClaimFailure(eq(sixth), any(), anyInt(), eq(2), any(), any())).thenReturn(Optional.of(3));
        Result capped = rec.record(sixth, QUEUED_0_C2);
        assertThat(capped.outcome()).isEqualTo(Outcome.TERMINATION_CAPPED);
        assertThat(capped.newCount()).as("count 는 올라가 3 이상으로 남는다").isEqualTo(3);
        assertThat(capped.backoffSeconds()).isEqualTo(300);
        verify(repo, never()).terminateClaimFailed(eq(sixth), any(), anyInt(), anyInt(), any());
        verify(repo, times(5)).budgetRelease(TODAY); // 앞선 종결 5건만 해제했고 상한에 걸린 6번째 작업의 예약은 그대로

        clock.set(T0.plusSeconds(10 * 60 + 1)); // 첫 종결이 창 밖으로
        UUID seventh = UUID.randomUUID();
        terminateOk(seventh);
        assertThat(rec.record(seventh, QUEUED_0_C2).outcome()).as("창이 지나 슬롯이 풀리면 다시 종결").isEqualTo(Outcome.TERMINATED);
    }

    @Test
    @DisplayName("속도 상한은 커밋에 성공한 종결만 센다: 롤백(예산 불일치)·0행·커밋 실패는 슬롯을 쓰지 않는다")
    void onlyCommittedTerminationsCount() {
        ClaimFailureRecorder rec = recorder(true);
        for (int i = 0; i < 5; i++) { // 롤백 5번
            UUID job = UUID.randomUUID();
            db(job, "QUEUED", 0, 2, TODAY);
            when(repo.terminateClaimFailed(eq(job), any(), anyInt(), anyInt(), any())).thenReturn(1);
            when(repo.budgetRelease(TODAY)).thenReturn(0);
            assertThat(rec.record(job, QUEUED_0_C2).outcome()).isEqualTo(Outcome.TERMINATION_BUDGET_MISMATCH);
        }
        UUID commitFails = UUID.randomUUID();
        terminateOk(commitFails);
        doThrow(new IllegalStateException("commit lost")).when(tm).commit(any());
        assertThat(rec.record(commitFails, QUEUED_0_C2).outcome()).isEqualTo(Outcome.RECORD_FAILED);
        org.mockito.Mockito.reset(tm);
        when(tm.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
        assertThat(rec.terminationsInWindow()).as("롤백·커밋 실패는 슬롯을 쓰지 않는다").isZero();

        UUID ok = UUID.randomUUID();
        terminateOk(ok);
        assertThat(rec.record(ok, QUEUED_0_C2).outcome()).isEqualTo(Outcome.TERMINATED);
        assertThat(rec.terminationsInWindow()).isEqualTo(1);
    }

    @Test
    @DisplayName("인스턴스 재시작(새 recorder)은 상한이 비워진다 — 메모리 기반의 한계(방지가 아니라 반응 시간만 번다)")
    void restartResetsCap() {
        ClaimFailureRecorder first = recorder(true);
        for (int i = 0; i < 5; i++) {
            UUID job = UUID.randomUUID();
            terminateOk(job);
            first.record(job, QUEUED_0_C2);
        }
        assertThat(first.terminationsInWindow()).isEqualTo(5);
        assertThat(recorder(true).terminationsInWindow()).isZero();
    }

    // ---- 보호 장치 순서: 확산 검출(시스템 결함 의심) 대 속도 상한 ----

    @Test
    @DisplayName("같은 시그니처의 서로 다른 작업 3개 → 확산 검출이 먼저 걸려 종결·기록 모두 건너뛴다. 속도 상한은 아직 쓰이지 않았다")
    void spreadDetectionBlocksBeforeCap() {
        ClaimFailureRecorder rec = recorder(true);
        for (int i = 0; i < 3; i++) {
            UUID job = UUID.randomUUID();
            terminateOk(job);
            rec.handle(poison(job, QUEUED_0_C2)); // 같은 phase·SQLState·예외 클래스
        }
        // 1·2번은 종결(승격 전), 3번에서 승격돼 건너뜀
        assertThat(rec.terminationsInWindow()).as("승격 전의 두 건만 종결되고 세 번째는 가드가 막는다").isEqualTo(2);
        verify(repo, times(2)).terminateClaimFailed(any(), any(), anyInt(), anyInt(), any());
        UUID after = UUID.randomUUID();
        terminateOk(after);
        rec.handle(poison(after, QUEUED_0_C2));
        verify(repo, never()).terminateClaimFailed(eq(after), any(), anyInt(), anyInt(), any());
        verify(repo, never()).lockForFailureRecord(after);
        assertThat(rec.terminationsInWindow()).isEqualTo(2);
    }

    @Test
    @DisplayName("시그니처가 다른 오류 5건이면 확산 검출을 피해 속도 상한이 발동한다(6번째는 종결하지 않고 비종결 기록)")
    void capReachedByDifferentSignatures() {
        ClaimFailureRecorder rec = recorder(true);
        String[] states = {"22001", "22002", "22003", "22004", "22005", "22007"};
        for (int i = 0; i < 6; i++) {
            UUID job = UUID.randomUUID();
            terminateOk(job);
            when(repo.recordClaimFailure(eq(job), any(), anyInt(), anyInt(), any(), any())).thenReturn(Optional.of(3));
            rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, job, QUEUED_0_C2, new SQLException("r", states[i])));
            if (i < 5) {
                verify(repo).terminateClaimFailed(eq(job), any(), anyInt(), anyInt(), any());
            } else {
                verify(repo, never()).terminateClaimFailed(eq(job), any(), anyInt(), anyInt(), any());
                verify(repo).recordClaimFailure(eq(job), any(), anyInt(), anyInt(), any(), any());
            }
        }
        assertThat(rec.terminationsInWindow()).isEqualTo(5);
    }

    @Test
    @DisplayName("서킷이 열려 있으면(시스템 결함 의심) 3회째여도 종결·기록 모두 건너뛰고 작업 행에 접근하지 않는다(count 불변)")
    void circuitOpenSkipsTermination() {
        for (int i = 0; i < 5; i++) {
            guard.onClaimFailure(new ClaimFailure(ClaimPhase.PICK, null, new SQLException("r", "08006")));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        terminateOk(JOB);
        recorder(true).handle(poison(JOB, QUEUED_0_C2));
        verify(repo, never()).lockForFailureRecord(any());
        verify(repo, never()).terminateClaimFailed(any(), any(), anyInt(), anyInt(), any());
        verifyNoInteractions(tm);
    }

    // ---- 예산 락 경합: 분류와 지연 ----

    @Test
    @DisplayName("종결의 예산 해제에서 난 55P03 은 TERMINATION_BUDGET_LOCK_BUSY(정상 경합). 재시도하지 않고 count 를 올리지 않는다")
    void budgetPhaseLockTimeoutIsBudgetLockBusy() {
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenThrow(new CannotAcquireLockException("x", lockTimeout()));
        assertThat(recorder(true).record(JOB, QUEUED_0_C2).outcome()).isEqualTo(Outcome.TERMINATION_BUDGET_LOCK_BUSY);
        verify(repo, times(1)).budgetRelease(TODAY);
        verify(repo, never()).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("작업 행 락 대기에서 난 55P03 은 기존 LOCK_BUSY 다 — 예산 락 경합으로 오분류하지 않는다(예산 단계 이전)")
    void jobRowLockTimeoutIsPlainLockBusy() {
        when(repo.lockForFailureRecord(JOB)).thenThrow(new CannotAcquireLockException("x", lockTimeout()));
        assertThat(recorder(true).record(JOB, QUEUED_0_C2).outcome()).isEqualTo(Outcome.LOCK_BUSY);
        verify(repo, never()).budgetRelease(any());
    }

    @Test
    @DisplayName("단계 표시는 시도마다 초기화된다: 1차 시도가 예산 단계에서 연결 오류로 끝나고 2차 시도의 작업 행 락 대기가 55P03 이어도 LOCK_BUSY 다(이전 표시가 남지 않음)")
    void budgetMarkerIsResetOnEveryRetry() {
        when(repo.lockForFailureRecord(JOB))
                .thenReturn(Optional.of(new LockedJob("QUEUED", 0, 2, TODAY)))
                .thenThrow(new CannotAcquireLockException("x", lockTimeout()));
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenThrow(new DataAccessResourceFailureException("x", new SQLException("r", "08006")));
        Result r = recorder(true).record(JOB, QUEUED_0_C2);
        assertThat(r.outcome()).isEqualTo(Outcome.LOCK_BUSY);
        verify(repo, times(2)).lockForFailureRecord(JOB);
    }

    @Test
    @DisplayName("예산 락 경합이면 별도 트랜잭션에서 seen(status·attempt·count) 세대로 가시 시각을 30초 미룬다. newCount 가 아니라 seen count 를 쓰고 count·예산은 건드리지 않는다. 서킷 비입력")
    void budgetLockBusyDelaysThirtySeconds() {
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenThrow(new CannotAcquireLockException("x", lockTimeout()));
        when(repo.holdVisibleTime(eq(JOB), eq("QUEUED"), eq(0), eq(2), any(), any())).thenReturn(1);
        recorder(true).handle(poison(JOB, QUEUED_0_C2));
        verify(repo).holdVisibleTime(JOB, "QUEUED", 0, 2, at(T0.plusSeconds(30)), at(T0));
        verify(repo, never()).recordClaimFailure(any(), any(), anyInt(), anyInt(), any(), any());
        assertThat(guard.breaker().consecutiveFailures()).isZero();
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("지연 결과 구분: 성공=BUDGET_LOCK_DELAYED(30초), 세대 불일치·이미 기록·종료=정상 경합이라 UPDATE 없음, 락 아래 0행=불변식 위반")
    void delayOutcomes() {
        ClaimFailureRecorder rec = recorder(true);
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(1);
        Result ok = rec.delay(JOB, QUEUED_0_C2);
        assertThat(ok.outcome()).isEqualTo(Outcome.BUDGET_LOCK_DELAYED);
        assertThat(ok.backoffSeconds()).isEqualTo(30);

        org.mockito.Mockito.reset(repo);
        db(JOB, "RUNNING", 1, 0, null);
        assertThat(rec.delay(JOB, QUEUED_0_C2).outcome()).as("세대가 바뀜").isEqualTo(Outcome.SUPERSEDED);
        db(JOB, "QUEUED", 0, 3, TODAY);
        assertThat(rec.delay(JOB, QUEUED_0_C2).outcome()).as("그 사이 기록으로 count 가 올라감").isEqualTo(Outcome.ALREADY_RECORDED);
        db(JOB, "FAILED", 0, 3, null);
        assertThat(rec.delay(JOB, QUEUED_0_C2).outcome()).as("이미 종료").isEqualTo(Outcome.NOT_RECORDABLE);
        verify(repo, never()).holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any());

        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(0);
        assertThat(rec.delay(JOB, QUEUED_0_C2).outcome()).as("락 아래 0행").isEqualTo(Outcome.UPDATE_ZERO_UNDER_LOCK);
    }

    @Test
    @DisplayName("지연 트랜잭션의 DB 오류는 DELAY_FAILED(HOLD_FAILED 아님)이고 ERROR 로 진단되며 서킷에 입력된다(5회 연속이면 open). 지연 중 작업 행 락 경합은 LOCK_BUSY 로 서킷 비입력")
    void delayFailureFeedsCircuitLockBusyDoesNot() {
        ClaimFailureRecorder rec = recorder(true);
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any())).thenThrow(new DataAccessResourceFailureException("x", new SQLException("r", "08006")));
        Result failed = rec.delay(JOB, QUEUED_0_C2);
        assertThat(failed.outcome()).isEqualTo(Outcome.DELAY_FAILED);
        assertThat(failed.failedSqlState()).isEqualTo("08006");

        for (int i = 0; i < 5; i++) {
            guard.onDelayResult(JOB, ClaimPhase.TRIGGER_READ, QUEUED_0_C2, failed);
        }
        assertThat(guard.breaker().state()).as("지연 실패 5회 연속 → 서킷 open").isEqualTo(State.OPEN);

        guard.reset();
        when(repo.lockForFailureRecord(JOB)).thenThrow(new CannotAcquireLockException("x", lockTimeout()));
        Result busy = rec.delay(JOB, QUEUED_0_C2);
        assertThat(busy.outcome()).isEqualTo(Outcome.LOCK_BUSY);
        for (int i = 0; i < 10; i++) {
            guard.onDelayResult(JOB, ClaimPhase.TRIGGER_READ, QUEUED_0_C2, busy);
        }
        assertThat(guard.breaker().consecutiveFailures()).isZero();
    }

    // ---- 서킷 회귀: 연속 5회 조건 ----

    @Test
    @DisplayName("회귀: 작업별 claim 오류 + 예산 락 경합 지연이 10번 연속돼도 서킷 연속 실패 카운터는 0, 상태는 CLOSED. 예산 락 경합 자체는 서킷 입력이 아니다")
    void repeatedBudgetLockBusyDoesNotOpenCircuit() {
        db(JOB, "QUEUED", 0, 2, TODAY);
        when(repo.terminateClaimFailed(any(), any(), anyInt(), anyInt(), any())).thenReturn(1);
        when(repo.budgetRelease(TODAY)).thenThrow(new CannotAcquireLockException("x", lockTimeout()));
        when(repo.holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any())).thenReturn(1);
        ClaimFailureRecorder rec = recorder(true);
        for (int i = 0; i < 10; i++) {
            rec.handle(poison(JOB, QUEUED_0_C2));
            clock.set(clock.instant().plusSeconds(31));
        }
        assertThat(guard.breaker().consecutiveFailures()).isZero();
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
        verify(repo, times(10)).holdVisibleTime(any(), any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("회귀: 같은 폴링의 원래 claim 오류가 시스템 계열(SQLState 08)이면 기존 정책대로 서킷에 입력된다(예산 락 경합 정책이 이를 가리지 않는다)")
    void originalSystemClaimErrorStillFeedsCircuit() {
        ClaimFailureRecorder rec = recorder(true);
        for (int i = 0; i < 5; i++) {
            rec.handle(new ClaimFailure(ClaimPhase.TRIGGER_READ, JOB, QUEUED_0_C2, new SQLException("r", "08006")));
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        verify(repo, never()).terminateClaimFailed(any(), any(), anyInt(), anyInt(), any());
    }
}
