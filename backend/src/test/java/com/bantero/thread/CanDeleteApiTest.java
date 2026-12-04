package com.bantero.thread;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import com.bantero.support.SqlRecorder;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** canDelete 계산 (계약 §3.3): 개발 사용자(HUMAN 픽스처) 본인의 ACTIVE 댓글만 true. 스레드 목록과 답글 목록 두 경로 모두 시험한다. */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class CanDeleteApiTest extends DatabaseTest {

    private static final UUID OTHER_HUMAN = UUID.fromString("00000000-0000-0000-0000-0000000000a3");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private UUID root; // 개발 사용자(HUMAN)의 원댓글
    private final Map<String, UUID> ids = new HashMap<>();

    private OffsetDateTime at(long s) {
        return T0.plusSeconds(s);
    }

    private UUID put(String name, UUID author, UUID parent, String status, long sec) {
        boolean deleted = "DELETED".equals(status);
        UUID id = db.comment(UUID.randomUUID(), POST_1, author, root, parent, deleted ? null : "본문", status, at(sec),
                deleted ? at(sec + 500) : null, null);
        ids.put(name, id);
        return id;
    }

    @BeforeEach
    void seed() {
        db.baseline();
        db.actor(OTHER_HUMAN, "HUMAN", "다른사람", null);
        root = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "원댓글", "ACTIVE", at(1), null, null);
        put("mineActive", HUMAN, root, "ACTIVE", 2);
        put("mineDeleted", HUMAN, root, "DELETED", 3);
        put("otherHuman", OTHER_HUMAN, root, "ACTIVE", 4);
        put("ai", AI, root, "ACTIVE", 5);
        // 부모는 개발 사용자의 댓글이지만 이 답글의 작성자는 다른 사람: 부모 작성자와 비교하면 안 된다.
        put("replyToMine", OTHER_HUMAN, ids.get("mineActive"), "ACTIVE", 6);
        SqlRecorder.clear();
    }

    private Map<UUID, Boolean> canDeleteFromThreads(String extraHeader) throws Exception {
        var req = get("/api/v1/posts/" + POST_1 + "/threads");
        if (extraHeader != null) {
            req = req.header(extraHeader, UUID.randomUUID().toString());
        }
        JsonNode item = json.readTree(mvc.perform(req).andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .get("items").get(0);
        Map<UUID, Boolean> result = new HashMap<>();
        result.put(UUID.fromString(item.get("root").get("id").asText()), item.get("root").get("canDelete").asBoolean());
        item.get("replies").forEach(r -> result.put(UUID.fromString(r.get("id").asText()), r.get("canDelete").asBoolean()));
        return result;
    }

    private Map<UUID, Boolean> canDeleteFromReplies() throws Exception {
        JsonNode items = json.readTree(mvc.perform(get("/api/v1/comments/" + root + "/replies")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("items");
        Map<UUID, Boolean> result = new HashMap<>();
        items.forEach(r -> result.put(UUID.fromString(r.get("id").asText()), r.get("canDelete").asBoolean()));
        return result;
    }

    private void assertExpected(Map<UUID, Boolean> actual, boolean includeRoot) {
        if (includeRoot) {
            assertThat(actual.get(root)).as("개발 사용자의 ACTIVE 원댓글").isTrue();
        }
        assertThat(actual.get(ids.get("mineActive"))).as("본인 ACTIVE 답글").isTrue();
        assertThat(actual.get(ids.get("mineDeleted"))).as("본인 DELETED").isFalse();
        assertThat(actual.get(ids.get("otherHuman"))).as("다른 사람").isFalse();
        assertThat(actual.get(ids.get("ai"))).as("AI").isFalse();
        assertThat(actual.get(ids.get("replyToMine"))).as("부모가 본인이어도 작성자가 다르면 false").isFalse();
    }

    @Test
    @DisplayName("스레드 목록: 본인의 ACTIVE 댓글만 true (원댓글·답글 모두)")
    void threadList() throws Exception {
        assertExpected(canDeleteFromThreads(null), true);
    }

    @Test
    @DisplayName("답글 목록: 같은 규칙")
    void replyList() throws Exception {
        assertExpected(canDeleteFromReplies(), false);
    }

    @Test
    @DisplayName("삭제된 원댓글은 본인 것이어도 false")
    void deletedRootIsNotDeletable() throws Exception {
        UUID deletedRoot = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, null, "DELETED", at(0), at(900), null);
        JsonNode first = json.readTree(mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads")).andReturn().getResponse().getContentAsString())
                .get("items").get(0).get("root");
        assertThat(first.get("id").asText()).isEqualTo(deletedRoot.toString());
        assertThat(first.get("canDelete").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("요청 헤더로 사용자 ID 를 보내도 무시한다(위조 불가)")
    void headersAreIgnored() throws Exception {
        for (String header : new String[] {"X-User-Id", "X-Dev-User-Id", "X-Actor-Id", "Authorization"}) {
            Map<UUID, Boolean> actual = canDeleteFromThreads(header);
            assertExpected(actual, true);
        }
        // AI 의 ID 를 사칭해도 AI 댓글은 삭제 불가
        var req = get("/api/v1/posts/" + POST_1 + "/threads").header("X-User-Id", AI.toString());
        JsonNode body = json.readTree(mvc.perform(req).andReturn().getResponse().getContentAsString());
        boolean found = false;
        for (JsonNode r : body.get("items").get(0).get("replies")) {
            if (r.get("id").asText().equals(ids.get("ai").toString())) {
                found = true;
                assertThat(r.get("canDelete").asBoolean()).isFalse();
            }
        }
        assertThat(found).as("AI 댓글이 응답에 있어야 단언이 실행된다").isTrue();
    }

    @Test
    @DisplayName("canDelete 계산은 쿼리를 늘리지 않는다(스레드 목록 5개, 답글 목록 2~3개)")
    void queryCountsUnchanged() throws Exception {
        SqlRecorder.clear();
        mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads")).andExpect(status().isOk());
        assertThat(SqlRecorder.statements()).hasSize(5);
        SqlRecorder.clear();
        mvc.perform(get("/api/v1/comments/" + root + "/replies")).andExpect(status().isOk());
        assertThat(SqlRecorder.statements()).hasSizeLessThanOrEqualTo(3);
    }
}
