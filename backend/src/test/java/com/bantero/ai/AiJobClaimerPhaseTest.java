package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bantero.ai.AiWorkerRepository.JobRow;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * claim 안의 단계 표시가 실제 코드 호출 지점마다 맞는지 확인한다(분류 단위 시험은 ctx 를 직접 만들기 때문에 이 누락을 못 잡는다). DB 없이 저장소를 목으로 대체한다.
 * RT-86(PICK 예외는 jobId 없는 식별 불가)과 RT-85 의 "jobId 는 PICK 행 이후에만"을 이 수준에서 확인한다.
 */
class AiJobClaimerPhaseTest {

    private static final Instant NOW = Instant.parse("2026-11-09T12:00:00Z");
    private static final LocalDate TODAY = LocalDate.ofInstant(NOW, ZoneOffset.UTC);
    private static final UUID JOB = UUID.randomUUID();

    private AiWorkerRepository repo;
    private PlatformTransactionManager tm;
    private AiJobClaimer claimer;

    @BeforeEach
    void setUp() {
        repo = mock(AiWorkerRepository.class);
        tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        claimer = new AiJobClaimer(repo, new AiSettings(AiMode.STUB, true, 30, Set.of("actor:nasa")),
                AiWorkerSettings.from(new MockEnvironment()), Clock.fixed(NOW, ZoneOffset.UTC), tm);
        when(repo.pickExpiredRunning(any())).thenReturn(Optional.empty());
    }

    private void queued(int attempt, LocalDate reserved) {
        when(repo.pickQueued(any())).thenReturn(Optional.of(new JobRow(JOB, "QUEUED", attempt, 0, UUID.randomUUID(), UUID.randomUUID(), reserved)));
    }

    private ClaimFailure failure() {
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> claimer.claim());
        assertThat(t).isInstanceOf(ClaimFailure.class);
        return (ClaimFailure) t;
    }

    @Test
    @DisplayName("PICK: 락 타임아웃 설정·pick 의 예외는 jobId 없음(식별 불가), 원 예외가 cause 로 보존된다")
    void pickFailuresHaveNoJobId() {
        SQLException boom = new SQLException("r", "08006");
        doThrow(new RuntimeException(boom)).when(repo).setLockTimeoutMs(anyLong());
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.PICK);
        assertThat(f.pickedJobId()).isNull();
        assertThat(f.getCause()).hasCause(boom);

        org.mockito.Mockito.reset(repo);
        when(repo.pickExpiredRunning(any())).thenReturn(Optional.empty());
        doThrow(new NullPointerException()).when(repo).pickQueued(any());
        f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.PICK);
        assertThat(f.pickedJobId()).isNull();
    }

    @Test
    @DisplayName("MAP: 행 매핑 실패는 id 를 먼저 읽은 경우에만 jobId 를 가진다")
    void mapFailureCarriesJobId() {
        doThrow(new AiWorkerRepository.RowMappingException(JOB, null, new NullPointerException())).when(repo).pickQueued(any());
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.MAP);
        assertThat(f.pickedJobId()).isEqualTo(JOB);
    }

    @Test
    @DisplayName("TRIGGER_READ: 트리거 읽기 실패와 트리거 부재(불변식)")
    void triggerReadPhase() {
        queued(0, TODAY);
        when(repo.triggerStatus(any())).thenThrow(new RuntimeException("x"));
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.TRIGGER_READ);
        assertThat(f.pickedJobId()).isEqualTo(JOB);

        org.mockito.Mockito.doReturn(Optional.empty()).when(repo).triggerStatus(any()); // 앞선 thenThrow 스텁을 다시 호출하지 않도록 doReturn
        f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.TRIGGER_READ);
        assertThat(f.getCause()).isInstanceOf(ClaimInvariantException.class);
    }

    @Test
    @DisplayName("BUDGET_B: 예약 날짜가 오늘이면 (b) 0행은 BUDGET_B 불변식 위반")
    void budgetB() {
        queued(0, TODAY);
        when(repo.triggerStatus(any())).thenReturn(Optional.of("ACTIVE"));
        when(repo.budgetConsumeReserved(TODAY)).thenReturn(0);
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.BUDGET_B);
        assertThat(f.getCause()).isInstanceOf(ClaimInvariantException.class);
        assertThat(ClaimFailureClassifier.classify(f, false).kind()).isEqualTo(ClaimClassification.Kind.BUDGET_INCONSISTENT);
    }

    @Test
    @DisplayName("BUDGET_C → BUDGET_D: 예약 날짜가 어제면 해제(c) 다음 새 소비(d) 순서로 단계가 바뀐다")
    void budgetCThenD() {
        queued(0, TODAY.minusDays(1));
        when(repo.triggerStatus(any())).thenReturn(Optional.of("ACTIVE"));
        when(repo.budgetRelease(any())).thenReturn(0);
        assertThat(failure().phase()).isEqualTo(ClaimPhase.BUDGET_C);

        when(repo.budgetRelease(any())).thenReturn(1);
        when(repo.budgetConsumeNew(any(), anyInt())).thenThrow(new RuntimeException(new SQLException("r", "23514")));
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.BUDGET_D);
        assertThat(ClaimFailureClassifier.classify(f, false).kind()).isEqualTo(ClaimClassification.Kind.BUDGET_INCONSISTENT);
    }

    @Test
    @DisplayName("BUDGET_C: 호출 전 취소(트리거 삭제) 경로의 해제 0행, 예약 날짜가 미래(E<D)인 경로의 해제 0행도 BUDGET_C")
    void budgetCOnOtherPaths() {
        queued(0, TODAY);
        when(repo.triggerStatus(any())).thenReturn(Optional.of("DELETED"));
        when(repo.closeClaimed(any(), any(), anyInt(), any(), any(), any())).thenReturn(1);
        when(repo.budgetRelease(any())).thenReturn(0);
        assertThat(failure().phase()).as("취소 경로").isEqualTo(ClaimPhase.BUDGET_C);

        queued(0, TODAY.plusDays(1));
        when(repo.triggerStatus(any())).thenReturn(Optional.of("ACTIVE"));
        when(repo.budgetConsumeNew(any(), anyInt())).thenReturn(1);
        assertThat(failure().phase()).as("E<D 경로").isEqualTo(ClaimPhase.BUDGET_C);
    }

    @Test
    @DisplayName("BUDGET_D: 재시도(예약 없음)의 새 소비 예외, 만료 RUNNING 복구의 새 소비 예외")
    void budgetDOnOtherPaths() {
        queued(1, null);
        when(repo.triggerStatus(any())).thenReturn(Optional.of("ACTIVE"));
        when(repo.budgetConsumeNew(any(), anyInt())).thenThrow(new RuntimeException("x"));
        assertThat(failure().phase()).as("재시도 경로").isEqualTo(ClaimPhase.BUDGET_D);

        when(repo.pickExpiredRunning(any())).thenReturn(Optional.of(new JobRow(JOB, "RUNNING", 1, 0, UUID.randomUUID(), UUID.randomUUID(), null)));
        assertThat(failure().phase()).as("복구 경로").isEqualTo(ClaimPhase.BUDGET_D);
    }

    @Test
    @DisplayName("JOB_UPDATE: 점유 UPDATE 의 0행은 불변식 위반, 예외는 작업별(JOB_SPECIFIC)")
    void jobUpdatePhase() {
        queued(0, TODAY);
        when(repo.triggerStatus(any())).thenReturn(Optional.of("ACTIVE"));
        when(repo.budgetConsumeReserved(TODAY)).thenReturn(1);
        when(repo.startRunning(any(), any(), anyInt(), any(), any())).thenReturn(0);
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.JOB_UPDATE);
        assertThat(ClaimFailureClassifier.classify(f, false).kind()).isEqualTo(ClaimClassification.Kind.INVARIANT);

        when(repo.startRunning(any(), any(), anyInt(), any(), any())).thenThrow(new RuntimeException(new SQLException("r", "23514")));
        f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.JOB_UPDATE);
        assertThat(ClaimFailureClassifier.classify(f, false).kind()).isEqualTo(ClaimClassification.Kind.JOB_SPECIFIC);
    }

    @Test
    @DisplayName("COMMIT: 콜백이 정상 종료한 뒤의 예외(커밋 실패)는 COMMIT 단계")
    void commitPhase() {
        when(repo.pickQueued(any())).thenReturn(Optional.empty());
        doThrow(new org.springframework.transaction.TransactionSystemException("commit")).when(tm).commit(any());
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.COMMIT);
        assertThat(f.pickedJobId()).isNull();
    }

    @Test
    @DisplayName("트랜잭션 시작 실패는 콜백 전이므로 PICK(식별 불가)")
    void transactionStartFailureIsPick() {
        when(tm.getTransaction(any())).thenThrow(new org.springframework.transaction.CannotCreateTransactionException("pool"));
        ClaimFailure f = failure();
        assertThat(f.phase()).isEqualTo(ClaimPhase.PICK);
        assertThat(ClaimFailureClassifier.classify(f, false).kind()).isEqualTo(ClaimClassification.Kind.SYSTEM);
    }

    @Test
    @DisplayName("정상 경로는 예외 없이 결과를 돌려준다")
    void happyPathUnchanged() {
        when(repo.pickQueued(any())).thenReturn(Optional.empty());
        assertThat(claimer.claim()).isInstanceOf(ClaimResult.Empty.class);
    }
}
