package com.bantero.ai;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** RT-53(D2 트리거 매트릭스)와 응답·DB 정합성(ADR 0009). 실제 PostgreSQL 위에서 HTTP 계층부터 시험한다. mode=stub 이지만 워커 코드는 없다. */
class AiTriggerApiTest extends AiApiTestBase {

    private Map<String, Object> job(JsonNode aiReply) {
        return jdbc.sql("select id, status, attempt_count, reserved_budget_date, agent_id, trigger_comment_id, model_id, failure_code from ai_reply_jobs where id = :id")
                .param("id", UUID.fromString(aiReply.get("jobId").asText())).query().singleRow();
    }

    @Test
    @DisplayName("RT-53: 사람이 나사 원댓글에 답글(깊이 1) → 201, aiReply QUEUED, 작업·예약이 DB 와 일치한다")
    void depth1TriggersJob() throws Exception {
        UUID key = UUID.randomUUID();
        JsonNode res = sendExpecting(201, key, "깊이1", nasaRoot);
        JsonNode ai = res.get("aiReply");
        assertThat(ai.get("status").asText()).isEqualTo("QUEUED");
        assertThat(ai.get("reason").isNull()).isTrue();

        // 응답을 DB 직접 조회와 대조한다(ADR 0009: 응답은 DB 의 실제 상태와 일치).
        Map<String, Object> row = job(ai);
        UUID commentId = UUID.fromString(res.get("comment").get("id").asText());
        assertThat(row.get("status")).isEqualTo("QUEUED");
        assertThat(row.get("attempt_count")).isEqualTo(0);
        assertThat(row.get("trigger_comment_id")).isEqualTo(commentId);
        assertThat(row.get("agent_id")).isEqualTo(AI);
        assertThat(row.get("model_id")).isNull();
        assertThat(count("select reserved_calls from ai_daily_budgets")).isEqualTo(1);
        assertThat(count("select consumed_calls from ai_daily_budgets")).isZero();
        assertThat(count("select limit_calls from ai_daily_budgets")).isEqualTo(30);
        assertThat(row.get("reserved_budget_date").toString()).isEqualTo(
                jdbc.sql("select budget_date_utc::text from ai_daily_budgets").query(String.class).single());
    }

    @Test
    @DisplayName("RT-53: 깊이 2·3 — 사람이 나사의 답글(어느 깊이든)에 다시 답하면 새 트리거다")
    void deeperRepliesTrigger() throws Exception {
        UUID human1 = comment(HUMAN, nasaRoot, nasaRoot, "사람 답글");
        UUID nasa2 = comment(AI, nasaRoot, human1, "나사 답글 2");
        assertThat(sendExpecting(201, UUID.randomUUID(), "깊이2", nasa2).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        UUID human2 = comment(HUMAN, nasaRoot, nasa2, "사람 답글 2");
        UUID nasa3 = comment(AI, nasaRoot, human2, "나사 답글 3");
        assertThat(sendExpecting(201, UUID.randomUUID(), "깊이3", nasa3).get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertThat(count("select count(*) from ai_reply_jobs")).isEqualTo(2);
        assertThat(count("select reserved_calls from ai_daily_budgets")).isEqualTo(2);
    }

    @Test
    @DisplayName("RT-53: 트리거가 아닌 경우 — 사람 원댓글, 사람→사람, 허용 목록 밖 AI, seed_key 없는 AI 는 aiReply=null 이고 작업·예약이 없다")
    void nonTriggersCreateNothing() throws Exception {
        UUID otherAi = UUID.fromString("00000000-0000-0000-0000-0000000000a3");
        db.actor(otherAi, "AI", "다른 AI", "actor:other");
        UUID otherAiComment = comment(otherAi, null, null, "다른 AI 댓글");
        UUID humanComment = comment(HUMAN, nasaRoot, nasaRoot, "사람 댓글");

        for (UUID parent : new UUID[] {null, humanComment, otherAiComment}) {
            JsonNode res = sendExpecting(201, UUID.randomUUID(), "비트리거", parent);
            assertThat(res.has("aiReply")).as("aiReply 키는 항상 있다").isTrue();
            assertThat(res.get("aiReply").isNull()).isTrue();
        }
        // 나사 actor 에 seed_key 가 없으면(허용 목록의 actor 가 DB 에 없는 경우와 같다) 나사 댓글에 답해도 트리거가 아니다.
        jdbc.sql("update actors set seed_key = null where id = :id").param("id", AI).update();
        assertThat(sendExpecting(201, UUID.randomUUID(), "seed 없음", nasaRoot).get("aiReply").isNull()).isTrue();

        assertThat(count("select count(*) from ai_reply_jobs")).isZero();
        assertThat(count("select count(*) from ai_daily_budgets")).isZero();
    }

    @Test
    @DisplayName("RT-53: 삭제된 나사 댓글에 답하면 기존대로 409(REPLY_TARGET_DELETED)이고 작업·예약·댓글이 생기지 않는다")
    void deletedNasaParentRejected() throws Exception {
        jdbc.sql("update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where id = :id").param("id", nasaRoot).update();
        long before = count("select count(*) from comments");
        sendExpecting(409, UUID.randomUUID(), "삭제된 부모", nasaRoot);
        assertThat(count("select count(*) from comments")).isEqualTo(before);
        assertThat(count("select count(*) from ai_reply_jobs")).isZero();
        assertThat(count("select count(*) from ai_daily_budgets")).isZero();
    }

    @Test
    @DisplayName("멱등 재생 200: 작업·예약을 새로 만들지 않고 같은 aiReply(jobId 포함)를 현재 상태로 돌려준다")
    void replayCreatesNothingNew() throws Exception {
        UUID key = UUID.randomUUID();
        JsonNode first = sendExpecting(201, key, "재생", nasaRoot);
        JsonNode replay = sendExpecting(200, key, "재생", nasaRoot);
        assertThat(replay.get("aiReply").get("jobId").asText()).isEqualTo(first.get("aiReply").get("jobId").asText());
        assertThat(replay.get("aiReply").get("status").asText()).isEqualTo("QUEUED");
        assertThat(count("select count(*) from ai_reply_jobs")).isEqualTo(1);
        assertThat(count("select reserved_calls from ai_daily_budgets")).isEqualTo(1);
        // 같은 키로 다른 요청은 409 이고 역시 아무것도 만들지 않는다.
        sendExpecting(409, key, "다른 본문", nasaRoot);
        assertThat(count("select count(*) from ai_reply_jobs")).isEqualTo(1);
    }

    @Test
    @DisplayName("RT-72: 재생 200 의 aiReply 는 작업 상태 6종을 DB 현재 상태 그대로 돌려주고, reason 은 FAILED 에서만 공개 코드이며 나머지는 null 이다")
    void replayShowsAllSixStatusesAndReasonOnlyForFailed() throws Exception {
        record Case(String status, String sets, String expectedReason) {}
        List<Case> cases = List.of(
                new Case("QUEUED", "status='QUEUED'", null),
                new Case("RUNNING", "status='RUNNING', attempt_count=1, lease_until=now()+interval '90 seconds', reserved_budget_date=null", null),
                new Case("SUCCEEDED", "status='SUCCEEDED', attempt_count=1, reserved_budget_date=null", null),
                new Case("SKIPPED", "status='SKIPPED', attempt_count=1, reserved_budget_date=null", null),
                new Case("CANCELLED", "status='CANCELLED', reserved_budget_date=null", null),
                new Case("FAILED", "status='FAILED', attempt_count=2, failure_code='ATTEMPTS_EXHAUSTED', reserved_budget_date=null", "GENERATION_FAILED"),
                new Case("FAILED", "status='FAILED', failure_code='BUDGET_LIMIT', reserved_budget_date=null", "BUDGET_LIMIT"),
                new Case("FAILED", "status='FAILED', failure_code='SOME_UNMAPPED_CODE', reserved_budget_date=null", "GENERATION_FAILED"));
        for (Case c : cases) {
            UUID key = UUID.randomUUID();
            JsonNode first = sendExpecting(201, key, "재생-" + c.status() + "-" + c.expectedReason(), nasaRoot);
            UUID jobId = UUID.fromString(first.get("aiReply").get("jobId").asText());
            jdbc.sql("update ai_reply_jobs set " + c.sets() + " where id = :id").param("id", jobId).update();

            JsonNode ai = sendExpecting(200, key, "재생-" + c.status() + "-" + c.expectedReason(), nasaRoot).get("aiReply");
            assertThat(ai.get("jobId").asText()).isEqualTo(jobId.toString());
            assertThat(ai.get("status").asText()).as("DB 현재 상태와 일치").isEqualTo(
                    jdbc.sql("select status from ai_reply_jobs where id = :id").param("id", jobId).query(String.class).single());
            assertThat(ai.get("status").asText()).isEqualTo(c.status());
            if (c.expectedReason() == null) {
                assertThat(ai.get("reason").isNull()).as(c.status() + " 의 reason").isTrue();
            } else {
                assertThat(ai.get("reason").asText()).isEqualTo(c.expectedReason());
            }
            assertThat(ai.toString()).as("내부 코드·재시도·lease 정보는 노출하지 않는다").doesNotContain("ATTEMPTS_EXHAUSTED").doesNotContain("attempt").doesNotContain("lease");
        }
    }

    @Test
    @DisplayName("재생 200: 트리거가 아니었던 댓글(작업 없음)은 aiReply=null 이다")
    void replayOfNonTriggerIsNull() throws Exception {
        UUID key = UUID.randomUUID();
        sendExpecting(201, key, "원댓글", null);
        assertThat(sendExpecting(200, key, "원댓글", null).get("aiReply").isNull()).isTrue();
    }
}
