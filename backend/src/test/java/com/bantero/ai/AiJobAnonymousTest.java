package com.bantero.ai;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.bantero.support.DatabaseTest;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * 사용자가 없을 때(기본 프로파일)의 작업 조회.
 * 익명: 작업 조회 2종은 공개 읽기 목록 밖이라 보안 체인이 401 로 막는다(ADR 0014 영향, 계약 §7 개정 R1·R8, PR-1(a) 이관.
 * 기존 CEO 승인 2026-11-02 의 단건 404·목록 200 빈 목록·activeOnly 400 은 익명에게 더는 나오지 않는다).
 * 체인을 통과했지만 actor 가 없는 경우(시험용 인증 사용자, 실제 계정은 PR-1(b))에는 기존 fail-closed 동작(단건 404·목록 빈 목록·activeOnly 400)을 그대로 검증한다.
 */
@AutoConfigureMockMvc
class AiJobAnonymousTest extends DatabaseTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private UUID job;

    @BeforeEach
    void seedJob() {
        db.baseline();
        UUID root = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "원댓글", "ACTIVE", OffsetDateTime.now().minusHours(2), null, null);
        UUID trigger = db.comment(UUID.randomUUID(), POST_1, HUMAN, root, root, "질문", "ACTIVE", OffsetDateTime.now().minusHours(1), null, null);
        job = UUID.randomUUID();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :t, 'QUEUED', 0, now(), current_date, now(), now())
                """).param("id", job).param("agent", AI).param("t", trigger).update();
    }

    @Test
    @DisplayName("익명: 단건(존재하는 작업)·목록·잘못된 activeOnly 모두 401 UNAUTHENTICATED 이고 세션 쿠키를 만들지 않는다")
    void anonymousIs401() throws Exception {
        for (String url : new String[] {
                "/api/v1/ai-reply-jobs/" + job,
                "/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true",
                "/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=false"}) {
            var res = mvc.perform(get(url)).andReturn().getResponse();
            assertThat(res.getStatus()).as(url).isEqualTo(401);
            assertThat(json.readTree(res.getContentAsString()).get("error").get("code").asText()).as(url).isEqualTo("UNAUTHENTICATED");
            assertThat(res.getHeaders("Set-Cookie")).as(url).isEmpty();
        }
    }

    @Test
    @DisplayName("체인 통과 + actor 없음: 단건은 (존재하는 작업이어도) 404 JOB_NOT_FOUND, 목록은 200 과 빈 items, 잘못된 activeOnly 는 400")
    void authenticatedWithoutActorKeepsFailClosed() throws Exception {
        var single = mvc.perform(get("/api/v1/ai-reply-jobs/" + job).with(user("security-test-user"))).andReturn().getResponse();
        assertThat(single.getStatus()).isEqualTo(404);
        assertThat(json.readTree(single.getContentAsString()).get("error").get("code").asText()).isEqualTo("JOB_NOT_FOUND");

        var list = mvc.perform(get("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true").with(user("security-test-user")))
                .andReturn().getResponse();
        assertThat(list.getStatus()).isEqualTo(200);
        assertThat(json.readTree(list.getContentAsString()).toString()).isEqualTo("{\"items\":[]}");
        // 잘못된 activeOnly 는 사용자 유무와 무관하게 400
        assertThat(mvc.perform(get("/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=false").with(user("security-test-user")))
                .andReturn().getResponse().getStatus()).isEqualTo(400);
    }
}
