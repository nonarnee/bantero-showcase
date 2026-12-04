package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 컨텍스트 읽기 실패 경로(CEO 2026-11-01 #4): claim 이 이미 커밋돼 슬롯이 소비됐는데 호출 전에 실패하면 RUNNING 을 남기고 허가증은 반납한다.
 * 호출은 수행되지 않았지만 슬롯은 소비된 상태이며, lease 만료 뒤 복구가 새 슬롯을 한 칸 더 소비해 다시 시도한다.
 */
class AiWorkerContextFailureTest extends AiWorkerTestBase {

    @MockitoSpyBean AiWorkerRepository repo;

    @Test
    @DisplayName("컨텍스트 읽기 실패: 호출 없음, 허가증 반납, 작업은 RUNNING(슬롯 1칸 소비됨) — lease 만료 뒤 복구가 슬롯을 한 칸 더 소비해 완료한다")
    void contextReadFailureLeavesRunningAndRecovers() throws Exception {
        Trigger t = trigger();
        doThrow(new DataAccessResourceFailureException("연결 실패")).when(repo).readContext(any(), anyInt());
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertThat(client.calls).as("호출은 수행되지 않았다").isEmpty();
        assertThat(worker.availablePermits()).isEqualTo(2);
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(attempt(t.jobId())).isEqualTo(1);
        assertThat(budget(day(T0))).as("호출이 없었는데도 슬롯 소비됨(한계)").containsExactly(0, 1);

        doCallRealMethod().when(repo).readContext(any(), anyInt());
        clock.set(T0.plusSeconds(91));
        worker.runOnce();
        assertThat(status(t.jobId())).isEqualTo("SUCCEEDED");
        assertThat(attempt(t.jobId())).isEqualTo(2);
        assertThat(aiCommentsOf(t.jobId())).isEqualTo(1);
        assertThat(budget(day(T0))).as("복구가 새 슬롯 한 칸 더 소비").containsExactly(0, 2);
    }
}
