package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.bantero.ai.AiReplyWorker.RunResult;
import com.bantero.ai.WorkerCircuitBreaker.State;
import java.sql.SQLException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** F4 1단계의 서비스 수준 시험(실제 PostgreSQL + 저장소 스파이): claim 예외 → 분류 → 서킷 → 복구. 작업·예산은 롤백돼 변하지 않는다. */
class AiWorkerClaimFailureTest extends AiWorkerTestBase {

    @MockitoSpyBean AiWorkerRepository repo;

    @Test
    @DisplayName("시스템 오류 5회 연속이면 서킷이 열려 claim 을 막고, 간격 뒤 연결 점검과 탐침 claim 이 성공하면 닫혀 작업이 처리된다")
    void systemFailuresOpenCircuitThenRecover() throws Exception {
        Trigger t = trigger();
        doThrow(new DataAccessResourceFailureException("연결 실패")).when(repo).pickExpiredRunning(any());

        for (int i = 0; i < 5; i++) {
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        assertThat(worker.runOnce()).isEqualTo(RunResult.CIRCUIT_OPEN);
        assertThat(worker.availablePermits()).as("막힌 폴링은 허가증을 쥐지 않는다").isEqualTo(2);
        assertThat(status(t.jobId())).isEqualTo("QUEUED");
        assertThat(attempt(t.jobId())).isZero();
        assertThat(budget(day(T0))).as("롤백돼 예약이 그대로").containsExactly(1, 0);

        // 간격(최대 36초) 뒤: 실제 DB 연결 점검(select 1) 통과 → 탐침 claim. 아직 고장이면 다시 열린다.
        clock.set(T0.plusSeconds(40));
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);

        doCallRealMethod().when(repo).pickExpiredRunning(any());
        clock.set(T0.plusSeconds(40 + 130)); // 재개방 간격(최대 72초)이 지난 뒤
        assertThat(worker.runOnce()).isEqualTo(RunResult.PROCESSED);
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("빈 큐(Empty)로 끝난 탐침 claim 도 서킷을 닫는다 — 워커가 claim 이 예외 없이 끝난 모든 결과에서 성공을 보고한다")
    void emptyQueueProbeClosesCircuit() {
        doThrow(new DataAccessResourceFailureException("연결 실패")).when(repo).pickExpiredRunning(any());
        for (int i = 0; i < 5; i++) {
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);

        doCallRealMethod().when(repo).pickExpiredRunning(any());
        clock.set(T0.plusSeconds(40)); // 간격(최대 36초) 뒤
        assertThat(worker.runOnce()).isEqualTo(RunResult.IDLE);
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("작업별 오류(poison)는 서킷을 열지 않는다: 매 실패가 CLAIM_FAILED 지만 CIRCUIT_OPEN 이 없고, 작업 상태·예산은 롤백된다 (F4 2단계: backoff 가 풀릴 때마다 반복, 종결은 3단계)")
    void jobSpecificFailuresDoNotOpenCircuit() throws Exception {
        Trigger t = trigger();
        doThrow(new DataIntegrityViolationException("x", new SQLException("r", "22001"))).when(repo).triggerStatus(any());

        for (int i = 0; i < 12; i++) {
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
            clock.set(clock.instant().plusSeconds(301)); // backoff(최대 5분)가 풀린 뒤 다시 선택된다
        }
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
        assertThat(status(t.jobId())).isEqualTo("QUEUED");
        assertThat(attempt(t.jobId())).isZero();
        assertThat(budget(day(T0))).containsExactly(1, 0);
        assertThat(client.calls).isEmpty();
    }

    @Test
    @DisplayName("스케줄러 스레드는 살아 있다: 분류 불가 예외도 runOnce 가 CLAIM_FAILED 로 돌려주고 던지지 않는다")
    void unclassifiedExceptionDoesNotEscape() throws Exception {
        trigger();
        doThrow(new IllegalArgumentException("알 수 없는 오류")).when(repo).pickExpiredRunning(any());
        assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
    }

    @Test
    @DisplayName("정상 폴링은 서킷 상태를 바꾸지 않는다 (회귀)")
    void healthyPathStaysClosed() throws Exception {
        Trigger t = trigger();
        assertThat(worker.runOnce()).isEqualTo(RunResult.PROCESSED);
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
        assertThat(worker.runOnce()).isEqualTo(RunResult.IDLE);
    }
}
