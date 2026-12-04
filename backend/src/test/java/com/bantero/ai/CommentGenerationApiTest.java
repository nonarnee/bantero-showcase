package com.bantero.ai;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Comment.generation(ADR 0009, CEO 조건부 승인 2026-10-31): 작업 model_id 가 stub- 로 시작하면 "STUB", 아니면 null. 목록 응답에서 배치 한 번으로 조회한다.
 * 워커가 없어 실제 AI 댓글은 생기지 않으므로 DB 에 직접 넣어 확인한다.
 */
class CommentGenerationApiTest extends AiApiTestBase {

    @MockitoSpyBean AiReplyJobRepository jobs;

    private UUID aiReplyWithJob(UUID trigger, String modelId) {
        UUID jobId = UUID.randomUUID();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, model_id, created_at, updated_at)
                values (:id, :agent, :trigger, 'SUCCEEDED', 1, now(), :model, now(), now())
                """).param("id", jobId).param("agent", AI).param("trigger", trigger).param("model", modelId).update();
        UUID comment = comment(AI, nasaRoot, trigger, "AI 생성 답글");
        jdbc.sql("update comments set generated_by_job_id = :job where id = :id").param("job", jobId).param("id", comment).update();
        return comment;
    }

    private JsonNode getJson(String url) throws Exception {
        return json.readTree(mvc.perform(get(url)).andReturn().getResponse().getContentAsString());
    }

    @Test
    @DisplayName("스레드 목록·답글 목록: stub- 모델이 만든 댓글만 generation=STUB, 사람·시드 AI·다른 모델이 만든 댓글은 null 이다")
    void generationInListsAndBatchQuery() throws Exception {
        UUID h1 = comment(HUMAN, nasaRoot, nasaRoot, "사람 1");
        UUID h2 = comment(HUMAN, nasaRoot, nasaRoot, "사람 2");
        UUID stub = aiReplyWithJob(h1, "stub-v1");
        UUID real = aiReplyWithJob(h2, "claude-sonnet-5-5");

        clearInvocations(jobs);
        JsonNode threads = getJson("/api/v1/posts/00000000-0000-0000-0000-0000000000b1/threads");
        verify(jobs, times(1)).findStubJobIds(any()); // generation 은 목록당 배치 한 번

        JsonNode item = threads.get("items").get(0);
        assertThat(item.get("root").get("generation").isNull()).as("시드 AI 원댓글은 null").isTrue();
        for (JsonNode r : item.get("replies")) {
            String id = r.get("id").asText();
            if (id.equals(stub.toString())) {
                assertThat(r.get("generation").asText()).isEqualTo("STUB");
            } else {
                assertThat(r.get("generation").isNull()).as(id).isTrue();
            }
            assertThat(r.has("generation")).isTrue();
        }
        assertThat(item.get("replies").toString()).contains(real.toString());

        JsonNode replies = getJson("/api/v1/comments/" + nasaRoot + "/replies");
        long stubs = 0;
        for (JsonNode r : replies.get("items")) {
            if (!r.get("generation").isNull()) {
                assertThat(r.get("id").asText()).isEqualTo(stub.toString());
                stubs++;
            }
        }
        assertThat(stubs).isEqualTo(1);
    }

    @Test
    @DisplayName("AI 작업이 만든 댓글이 없으면 generation 용 추가 쿼리가 없다(ai_reply_jobs 를 읽지 않는다)")
    void noExtraQueryWithoutGeneratedComments() throws Exception {
        comment(HUMAN, nasaRoot, nasaRoot, "사람 답글");
        clearInvocations(jobs);
        JsonNode threads = getJson("/api/v1/posts/00000000-0000-0000-0000-0000000000b1/threads");
        verify(jobs, never()).findStubJobIds(any());
        assertThat(threads.get("items").get(0).get("root").has("generation")).isTrue();
    }

    @Test
    @DisplayName("등록 응답의 comment 에도 generation 키가 있고 사람 댓글은 null 이다")
    void createResponseHasGenerationKey() throws Exception {
        JsonNode res = sendExpecting(201, UUID.randomUUID(), "응답 키 확인", nasaRoot);
        assertThat(res.get("comment").has("generation")).isTrue();
        assertThat(res.get("comment").get("generation").isNull()).isTrue();
    }
}
