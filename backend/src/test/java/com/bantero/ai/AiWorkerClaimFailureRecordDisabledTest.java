package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.bantero.ai.AiReplyWorker.RunResult;
import com.bantero.ai.WorkerCircuitBreaker.State;
import java.sql.SQLException;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * {@code bantero.ai.worker.claim-failure-record.enabled=false} 는 F4 1단계 동작으로 돌아간다: 분류·로그·서킷·확산 검출은 그대로이고,
 * 작업 행(claim_failure_count·next_attempt_at·lease_until)을 읽거나 쓰지 않는다. poison 은 매 폴링 다시 선택된다(앞줄 막힘, 알려진 제한).
 */
@TestPropertySource(properties = "bantero.ai.worker.claim-failure-record.enabled=false")
class AiWorkerClaimFailureRecordDisabledTest extends AiWorkerTestBase {

    @MockitoSpyBean AiWorkerRepository repo;

    @Test
    @DisplayName("꺼짐: poison 은 같은 시각의 매 폴링에서 다시 선택되고 작업 행·예산은 변하지 않는다 (1단계 동작)")
    void disabledKeepsStageOneBehavior() throws Exception {
        Trigger t = trigger();
        doThrow(new DataIntegrityViolationException("x", new SQLException("r", "22001"))).when(repo).triggerStatus(any());
        Instant before = instant(job(t.jobId()).get("next_attempt_at"));
        for (int i = 0; i < 6; i++) {
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        }
        assertThat(((Number) job(t.jobId()).get("claim_failure_count")).intValue()).isZero();
        assertThat(instant(job(t.jobId()).get("next_attempt_at"))).isEqualTo(before);
        assertThat(status(t.jobId())).isEqualTo("QUEUED");
        assertThat(budget(day(T0))).containsExactly(1, 0);
        assertThat(guard.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("꺼짐에서도 서킷은 1단계 그대로 동작한다: 시스템 오류 5회 연속이면 열리고 claim 을 막는다")
    void circuitStillWorksWhenDisabled() throws Exception {
        trigger();
        doThrow(new DataAccessResourceFailureException("연결 실패")).when(repo).pickExpiredRunning(any());
        for (int i = 0; i < 5; i++) {
            assertThat(worker.runOnce()).isEqualTo(RunResult.CLAIM_FAILED);
        }
        assertThat(guard.breaker().state()).isEqualTo(State.OPEN);
        assertThat(worker.runOnce()).isEqualTo(RunResult.CIRCUIT_OPEN);
    }
}
