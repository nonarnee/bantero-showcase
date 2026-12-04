package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * 실제 스케줄러 + 실제 StubAiReplyClient 의 끝에서 끝까지(시도별 시나리오 {@code transient,reply}). 폴링은 100ms.
 * 이 컨텍스트의 폴러가 다른 시험의 작업을 건드리지 않도록 시험이 끝나면 컨텍스트를 닫는다(@DirtiesContext).
 */
@DirtiesContext
@TestPropertySource(properties = {"bantero.ai.worker.auto-poll=true", "bantero.ai.worker.poll-interval-ms=100",
        "bantero.ai.stub.scenario=transient,reply", "bantero.ai.transient-backoff-seconds=0"})
class AiWorkerSchedulerTest extends AiApiTestBase {

    @Test
    @DisplayName("스케줄러가 등록된 트리거를 처리한다: 1회차 Transient → 즉시 재시도 → 2회차 Reply, model_id 는 stub- 접두어, 소비 2칸")
    void schedulerProcessesTrigger() throws Exception {
        JsonNode res = sendExpecting(201, UUID.randomUUID(), "스케줄러 시험 질문", nasaRoot);
        UUID jobId = UUID.fromString(res.get("aiReply").get("jobId").asText());
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        String status = "QUEUED";
        while (System.nanoTime() < deadline) {
            status = jdbc.sql("select status from ai_reply_jobs where id = :id").param("id", jobId).query(String.class).single();
            if ("SUCCEEDED".equals(status)) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(status).isEqualTo("SUCCEEDED");
        var row = jdbc.sql("select attempt_count, model_id from ai_reply_jobs where id = :id").param("id", jobId).query().singleRow();
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(ModelIds.isStub((String) row.get("model_id"))).isTrue();
        assertThat(count("select count(*) from comments where generated_by_job_id = '" + jobId + "'")).isEqualTo(1);
        assertThat(count("select consumed_calls from ai_daily_budgets")).isEqualTo(2);
    }
}
