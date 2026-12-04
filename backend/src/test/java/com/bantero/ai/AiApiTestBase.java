package com.bantero.ai;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.POST_1;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.bantero.support.DatabaseTest;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * PR ② API 시험의 공통 기반(local 프로파일, 개발 사용자 = HUMAN). 기본 설정은 mode=stub + worker.enabled=true 다:
 * 이 조합은 부팅 검사를 통과시키기 위한 설정이며 PR ② 에는 워커 코드가 없다. 하위 클래스가 {@code @TestPropertySource} 로 덮어쓴다.
 * 나사 = DbFixtures.AI(seed_key actor:nasa), 나사 원댓글 {@link #nasaRoot}.
 */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = {
        "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1",
        "bantero.ai.mode=stub", "bantero.ai.worker.enabled=true"})
abstract class AiApiTestBase extends DatabaseTest {

    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper json;

    protected UUID nasaRoot;
    private int seq;

    @BeforeEach
    void seedNasa() {
        db.baseline();
        jdbc.sql("update actors set seed_key = 'actor:nasa' where id = :id").param("id", AI).update();
        nasaRoot = comment(AI, null, null, "나사 원댓글");
    }

    /** 직접 INSERT 한 ACTIVE 댓글. 시각은 호출마다 1분씩 늦춰 부모보다 항상 뒤다. */
    protected UUID comment(UUID author, UUID root, UUID replyTo, String body) {
        return db.comment(UUID.randomUUID(), POST_1, author, root, replyTo, body, "ACTIVE",
                OffsetDateTime.now().minusHours(1).plusMinutes(++seq), null, null);
    }

    protected ResultActions send(UUID key, String text, UUID replyTo) throws Exception {
        String body = "{\"body\":\"" + text + "\",\"replyToCommentId\":" + (replyTo == null ? "null" : "\"" + replyTo + "\"") + "}";
        return mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").contentType(MediaType.APPLICATION_JSON)
                .content(body).header("Idempotency-Key", key.toString()));
    }

    /** 상태 코드를 단언하고 응답 JSON 을 돌려준다. */
    protected JsonNode sendExpecting(int status, UUID key, String text, UUID replyTo) throws Exception {
        String res = send(key, text, replyTo).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().is(status))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(res);
    }

    protected long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }
}
