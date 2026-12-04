package com.bantero.comment;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.POST_2;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import com.bantero.support.SqlRecorder;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** POST /api/v1/posts/{postId}/comments (계약 §3.5, §4): 개발 사용자 = DbFixtures.HUMAN. 실제 PostgreSQL 위에서 HTTP 계층부터 시험한다. */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class CommentCreateApiTest extends DatabaseTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void seed() {
        db.baseline();
        SqlRecorder.clear();
    }

    private MockHttpServletRequestBuilder request(UUID postId, UUID key, String body) {
        var b = post("/api/v1/posts/" + postId + "/comments").contentType(MediaType.APPLICATION_JSON).content(body);
        return key == null ? b : b.header("Idempotency-Key", key.toString());
    }

    private static String body(String text, UUID replyTo) {
        return "{\"body\":\"" + text + "\",\"replyToCommentId\":" + (replyTo == null ? "null" : "\"" + replyTo + "\"") + "}";
    }

    private ResultActions send(UUID postId, UUID key, String text, UUID replyTo) throws Exception {
        return mvc.perform(request(postId, key, body(text, replyTo)));
    }

    private UUID createRoot(UUID postId, String text) throws Exception {
        String res = send(postId, UUID.randomUUID(), text, null).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(json.readTree(res).path("comment").path("id").asString());
    }

    private UUID createReply(UUID postId, UUID parent, String text) throws Exception {
        String res = send(postId, UUID.randomUUID(), text, parent).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(json.readTree(res).path("comment").path("id").asString());
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.sql("select id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at from comments where id = :id")
                .param("id", id).query((rs, n) -> Map.<String, Object>of(
                        "post", rs.getObject("post_id", UUID.class), "author", rs.getObject("author_id", UUID.class),
                        "root", java.util.Optional.ofNullable(rs.getObject("root_comment_id", UUID.class)),
                        "replyTo", java.util.Optional.ofNullable(rs.getObject("reply_to_comment_id", UUID.class)),
                        "body", rs.getString("body"), "status", rs.getString("status"),
                        "createdAt", rs.getObject("created_at", OffsetDateTime.class).toInstant())).single();
    }

    private long count() {
        return jdbc.sql("select count(*) from comments").query(Long.class).single();
    }

    private long keys() {
        return jdbc.sql("select count(*) from idempotency_requests").query(Long.class).single();
    }

    @Test
    @DisplayName("201 원댓글: 응답 형태, 작성자는 개발 사용자, 루트·부모 null, canDelete true, createdAt 은 DB 저장값")
    void createsRoot() throws Exception {
        UUID key = UUID.randomUUID();
        String res = send(POST_1, key, "  첫 댓글  ", null)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.comment.postId").value(POST_1.toString()))
                .andExpect(jsonPath("$.comment.rootCommentId").doesNotExist())
                .andExpect(jsonPath("$.comment.replyToCommentId").doesNotExist())
                .andExpect(jsonPath("$.comment.author.id").value(HUMAN.toString()))
                .andExpect(jsonPath("$.comment.author.kind").value("HUMAN"))
                .andExpect(jsonPath("$.comment.body").value("첫 댓글"))
                .andExpect(jsonPath("$.comment.status").value("ACTIVE"))
                .andExpect(jsonPath("$.comment.canDelete").value(true))
                .andExpect(jsonPath("$.aiReply").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        JsonNode comment = json.readTree(res).path("comment");
        Map<String, Object> db = row(UUID.fromString(comment.path("id").asString()));
        assertThat(Instant.parse(comment.path("createdAt").asString())).isEqualTo(db.get("createdAt"));
        assertThat(db.get("body")).isEqualTo("첫 댓글");
        assertThat(keys()).isEqualTo(1);
    }

    @Test
    @DisplayName("201 답글: 원댓글에 답하면 root=부모, 답글에 답하면 root=원댓글. 작성자·루트는 서버가 정하고 본문의 값은 무시한다")
    void rootCommentIsComputedByServer() throws Exception {
        UUID root = createRoot(POST_1, "원");
        UUID r1 = createReply(POST_1, root, "답1");
        assertThat(row(r1).get("root")).isEqualTo(java.util.Optional.of(root));
        assertThat(row(r1).get("replyTo")).isEqualTo(java.util.Optional.of(root));

        // 클라이언트가 authorId·rootCommentId 를 보내도 무시된다.
        String forged = "{\"body\":\"답2\",\"replyToCommentId\":\"" + r1 + "\",\"authorId\":\"" + AI + "\",\"rootCommentId\":\"" + r1 + "\"}";
        String res = mvc.perform(request(POST_1, UUID.randomUUID(), forged)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.comment.author.id").value(HUMAN.toString()))
                .andExpect(jsonPath("$.comment.rootCommentId").value(root.toString()))
                .andExpect(jsonPath("$.comment.replyToCommentId").value(r1.toString()))
                .andExpect(jsonPath("$.comment.replyToAuthor.id").value(HUMAN.toString()))
                .andReturn().getResponse().getContentAsString();
        UUID r2 = UUID.fromString(json.readTree(res).path("comment").path("id").asString());
        assertThat(row(r2).get("root")).isEqualTo(java.util.Optional.of(root));
        assertThat(row(r2).get("author")).isEqualTo(HUMAN);
    }

    @Test
    @DisplayName("답글 시각: 부모보다 엄격히 크다. 부모가 1시간 미래여도 정확히 +1µs(GREATEST), SQL 도 부모 FOR SHARE 와 GREATEST 를 쓴다")
    void replyTimeIsAfterParent() throws Exception {
        OffsetDateTime future = OffsetDateTime.now().plusHours(1).truncatedTo(ChronoUnit.MICROS);
        UUID parent = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "미래 부모", "ACTIVE", future, null, null);
        SqlRecorder.clear();
        UUID reply = createReply(POST_1, parent, "답");
        assertThat((Instant) row(reply).get("createdAt")).isEqualTo(future.toInstant().plus(1, ChronoUnit.MICROS));

        List<String> sql = SqlRecorder.statements().stream().map(s -> s.replaceAll("\\s+", " ").toLowerCase()).toList();
        assertThat(sql).anyMatch(s -> s.contains("from comments c where c.id = ? and c.post_id = ? for share"));
        assertThat(sql).anyMatch(s -> s.startsWith("insert into comments") && s.contains("greatest(clock_timestamp(), p.created_at + interval '1 microsecond')"));
        assertThat(sql).anyMatch(s -> s.contains("on conflict (actor_id, key) do nothing"));
    }

    @Test
    @DisplayName("멱등 재생: 같은 키+같은 요청은 200, 같은 댓글, 같은 createdAt, 댓글·키 행은 1개")
    void replaySameRequest() throws Exception {
        UUID key = UUID.randomUUID();
        String first = send(POST_1, key, "한 번만", null).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String second = send(POST_1, key, "한 번만", null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(second).path("comment")).isEqualTo(json.readTree(first).path("comment"));
        assertThat(count()).isEqualTo(1);
        assertThat(keys()).isEqualTo(1);
    }

    @Test
    @DisplayName("정규화한 본문이 같으면 같은 요청이다: 앞뒤 공백·CRLF 차이는 재생이다")
    void replayUsesNormalizedBody() throws Exception {
        UUID key = UUID.randomUUID();
        send(POST_1, key, "가\\r\\n나", null).andExpect(status().isCreated());
        send(POST_1, key, " 가\\n나 ", null).andExpect(status().isOk());
        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("409 IDEMPOTENCY_CONFLICT: 같은 키에 다른 본문·다른 부모·다른 게시글. 새 댓글은 생기지 않는다")
    void sameKeyDifferentRequest() throws Exception {
        UUID root = createRoot(POST_1, "원");
        UUID other = createRoot(POST_1, "다른 원");
        UUID key = UUID.randomUUID();
        send(POST_1, key, "본문", root).andExpect(status().isCreated());
        long before = count();
        send(POST_1, key, "다른 본문", root).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        send(POST_1, key, "본문", other).andExpect(status().isConflict());
        send(POST_1, key, "본문", null).andExpect(status().isConflict());
        send(POST_2, key, "본문", null).andExpect(status().isConflict());
        assertThat(count()).isEqualTo(before);
    }

    @Test
    @DisplayName("계약 §4: 같은 키+다른 해시라도 본문이 무효면 409 가 아니라 400 이다(검증이 선점보다 먼저)")
    void invalidBodyBeatsConflict() throws Exception {
        UUID key = UUID.randomUUID();
        send(POST_1, key, "본문", null).andExpect(status().isCreated());
        send(POST_1, key, "", null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("재생은 재검증하지 않는다: 최초 성공 뒤 부모가 삭제돼도 같은 키 재전송은 200 이고 삭제 상태가 아니라 댓글의 현재 상태를 보여 준다")
    void replayAfterParentDeleted() throws Exception {
        UUID root = createRoot(POST_1, "원");
        UUID key = UUID.randomUUID();
        send(POST_1, key, "답", root).andExpect(status().isCreated());
        jdbc.sql("update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where id = :id").param("id", root).update();
        send(POST_1, key, "답", root).andExpect(status().isOk()).andExpect(jsonPath("$.comment.status").value("ACTIVE"));
        // 새 키로는 삭제된 부모에 답글을 달 수 없다.
        send(POST_1, UUID.randomUUID(), "또 답", root).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("REPLY_TARGET_DELETED"));
    }

    @Test
    @DisplayName("재생: 댓글이 이후 삭제됐다면 현재 상태(DELETED, body null)로 다시 그린다(ADR 0003)")
    void replayShowsCurrentState() throws Exception {
        UUID key = UUID.randomUUID();
        String res = send(POST_1, key, "곧 삭제", null).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(json.readTree(res).path("comment").path("id").asString());
        jdbc.sql("update comments set status='DELETED', body=null, deleted_at=clock_timestamp() where id = :id").param("id", id).update();
        send(POST_1, key, "곧 삭제", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.comment.status").value("DELETED"))
                .andExpect(jsonPath("$.comment.body").doesNotExist())
                .andExpect(jsonPath("$.comment.canDelete").value(false));
    }

    @Test
    @DisplayName("404/409 는 키를 소비하지 않는다: 실패한 요청의 키로 나중에 성공할 수 있다")
    void failuresDoNotConsumeKey() throws Exception {
        UUID key = UUID.randomUUID();
        send(POST_1, key, "답", UUID.randomUUID()).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("REPLY_TARGET_NOT_FOUND"));
        send(UUID.randomUUID(), key, "본문", null).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("POST_NOT_FOUND"));
        assertThat(keys()).isZero();
        send(POST_1, key, "답", null).andExpect(status().isCreated());
        assertThat(keys()).isEqualTo(1);
    }

    @Test
    @DisplayName("404 REPLY_TARGET_NOT_FOUND: 다른 게시글의 댓글을 부모로 지정할 수 없다")
    void parentInOtherPost() throws Exception {
        UUID inPost2 = createRoot(POST_2, "다른 글");
        send(POST_1, UUID.randomUUID(), "답", inPost2).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("REPLY_TARGET_NOT_FOUND"));
        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("400: Idempotency-Key 누락·형식 오류(비정규 형식 포함)")
    void keyValidation() throws Exception {
        mvc.perform(request(POST_1, null, body("본문", null))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_MISSING"));
        for (String bad : new String[] {"not-a-uuid", "1-1-1-1-1", "", " ", "00000000-0000-0000-0000-00000000000g"}) {
            mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").header("Idempotency-Key", bad)
                            .contentType(MediaType.APPLICATION_JSON).content(body("본문", null)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments").header("Idempotency-Key", "nope")
                        .contentType(MediaType.APPLICATION_JSON).content(body("본문", null)))
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_INVALID"));
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("400 VALIDATION_ERROR: 빈 본문·공백·1001자·NUL(이스케이프)·불가시 문자·깨진 replyToCommentId. fieldErrors 에 body 가 담긴다")
    void bodyValidation() throws Exception {
        for (String bad : new String[] {"", "   ", "가".repeat(1001), "a\\u0000b", "a\\u200Bb", "\\u200B", "\\ud800"}) {
            send(POST_1, UUID.randomUUID(), bad, null).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.error.fieldErrors[0].field").value("body"));
        }
        mvc.perform(request(POST_1, UUID.randomUUID(), "{\"body\":\"x\",\"replyToCommentId\":\"abc\"}")).andExpect(status().isBadRequest());
        mvc.perform(request(POST_1, UUID.randomUUID(), "{\"replyToCommentId\":null}")).andExpect(status().isBadRequest());
        assertThat(count()).isZero();
        assertThat(keys()).isZero();
    }

    @Test
    @DisplayName("본문 1000자·이모지 1000개는 저장된다(코드 포인트 기준)")
    void maxLengthBodies() throws Exception {
        send(POST_1, UUID.randomUUID(), "가".repeat(1000), null).andExpect(status().isCreated());
        send(POST_1, UUID.randomUUID(), "😀".repeat(1000), null).andExpect(status().isCreated());
        send(POST_1, UUID.randomUUID(), "😀".repeat(1001), null).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("404 POST_NOT_FOUND: 없는 게시글. 경로 변수가 UUID 가 아니면 400")
    void postNotFound() throws Exception {
        send(UUID.randomUUID(), UUID.randomUUID(), "본문", null).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/posts/not-a-uuid/comments").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(body("본문", null))).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("작성한 댓글은 스레드 목록·답글 목록 API 로 바로 조회된다")
    void visibleInReadApis() throws Exception {
        UUID root = createRoot(POST_1, "원");
        createReply(POST_1, root, "답");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/posts/" + POST_1 + "/threads"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].root.id").value(root.toString()))
                .andExpect(jsonPath("$.items[0].replyCount").value(1))
                .andExpect(jsonPath("$.items[0].replies[0].body").value("답"));
    }
}
