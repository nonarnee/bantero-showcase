package com.bantero.comment;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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

/** DELETE /api/v1/comments/{commentId} (계약 §3.4, ADR 0004, RT-14): 개발 사용자 = DbFixtures.HUMAN. */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class CommentDeleteApiTest extends DatabaseTest {

    private static final UUID OTHER_HUMAN = UUID.fromString("00000000-0000-0000-0000-0000000000a3");

    @Autowired MockMvc mvc;

    @BeforeEach
    void seed() {
        db.baseline();
        db.actor(OTHER_HUMAN, "HUMAN", "다른사람", null);
        SqlRecorder.clear();
    }

    private UUID comment(UUID author, UUID root, UUID parent, String status, OffsetDateTime createdAt) {
        boolean deleted = "DELETED".equals(status);
        return db.comment(UUID.randomUUID(), POST_1, author, root, parent, deleted ? null : "본문", status, createdAt,
                deleted ? createdAt.plusSeconds(500) : null, null);
    }

    private ResultActions del(UUID id) throws Exception {
        return mvc.perform(delete("/api/v1/comments/" + id));
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.sql("select author_id, root_comment_id, reply_to_comment_id, post_id, body, status, created_at, deleted_at from comments where id = :id")
                .param("id", id).query((rs, n) -> {
                    var m = new java.util.HashMap<String, Object>();
                    for (String c : List.of("author_id", "root_comment_id", "reply_to_comment_id", "post_id")) {
                        m.put(c, rs.getObject(c, UUID.class));
                    }
                    m.put("body", rs.getString("body"));
                    m.put("status", rs.getString("status"));
                    var created = rs.getObject("created_at", OffsetDateTime.class);
                    var deletedAt = rs.getObject("deleted_at", OffsetDateTime.class);
                    m.put("created_at", created.toInstant());
                    m.put("deleted_at", deletedAt == null ? null : deletedAt.toInstant());
                    return m;
                }).single();
    }

    @Test
    @DisplayName("204: 내 ACTIVE 댓글 삭제 — DELETED·body NULL·deleted_at 기록, id·작성자·관계·created_at 유지, 응답 본문 없음")
    void deletesOwnComment() throws Exception {
        UUID root = comment(HUMAN, null, null, "ACTIVE", T0.plusSeconds(1));
        UUID reply = comment(HUMAN, root, root, "ACTIVE", T0.plusSeconds(2));
        Map<String, Object> before = row(reply);
        del(reply).andExpect(status().isNoContent()).andExpect(result -> assertThat(result.getResponse().getContentAsByteArray()).isEmpty());
        Map<String, Object> after = row(reply);
        assertThat(after.get("status")).isEqualTo("DELETED");
        assertThat(after.get("body")).isNull();
        assertThat(after.get("deleted_at")).isNotNull();
        for (String keep : List.of("author_id", "root_comment_id", "reply_to_comment_id", "post_id", "created_at")) {
            assertThat(after.get(keep)).as(keep).isEqualTo(before.get(keep));
        }
        assertThat(row(root).get("status")).isEqualTo("ACTIVE"); // 부모는 건드리지 않는다
    }

    @Test
    @DisplayName("204 멱등: 이미 삭제된 내 댓글을 다시 지워도 204 이고 deleted_at 을 덮어쓰지 않는다")
    void deleteIsIdempotent() throws Exception {
        UUID id = comment(HUMAN, null, null, "ACTIVE", T0.plusSeconds(1));
        del(id).andExpect(status().isNoContent());
        Instant first = (Instant) row(id).get("deleted_at");
        del(id).andExpect(status().isNoContent());
        del(id).andExpect(status().isNoContent());
        assertThat(row(id).get("deleted_at")).isEqualTo(first);
    }

    @Test
    @DisplayName("403/404 표: 타인·AI·삭제된 타인 댓글은 403 FORBIDDEN 이고 행이 변하지 않는다, 없는 ID 는 404 COMMENT_NOT_FOUND")
    void forbiddenAndNotFound() throws Exception {
        UUID others = comment(OTHER_HUMAN, null, null, "ACTIVE", T0.plusSeconds(1));
        UUID ai = comment(AI, null, null, "ACTIVE", T0.plusSeconds(2));
        UUID othersDeleted = comment(OTHER_HUMAN, null, null, "DELETED", T0.plusSeconds(3));
        UUID aiDeleted = comment(AI, null, null, "DELETED", T0.plusSeconds(4));
        List<Map<String, Object>> before = List.of(row(others), row(ai), row(othersDeleted), row(aiDeleted));
        for (UUID id : List.of(others, ai, othersDeleted, aiDeleted)) {
            del(id).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        }
        assertThat(List.of(row(others), row(ai), row(othersDeleted), row(aiDeleted))).isEqualTo(before);
        del(UUID.randomUUID()).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("COMMENT_NOT_FOUND"));
    }

    @Test
    @DisplayName("본문·Idempotency-Key 가 붙은 DELETE 는 무시하고 정상 처리한다. UUID 가 아닌 ID 는 400")
    void ignoresBodyAndKeyAndValidatesPath() throws Exception {
        UUID id = comment(HUMAN, null, null, "ACTIVE", T0.plusSeconds(1));
        mvc.perform(delete("/api/v1/comments/" + id).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"무시\"}")).andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/comments/not-a-uuid")).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("deleted_at 은 created_at 보다 이르지 않다: created_at 이 1시간 미래여도 GREATEST 로 created_at 이상")
    void deletedAtIsNotBeforeCreatedAt() throws Exception {
        OffsetDateTime future = OffsetDateTime.now().plusHours(1).truncatedTo(ChronoUnit.MICROS);
        UUID id = comment(HUMAN, null, null, "ACTIVE", future);
        del(id).andExpect(status().isNoContent());
        assertThat((Instant) row(id).get("deleted_at")).isAfterOrEqualTo(future.toInstant());
    }

    @Test
    @DisplayName("SQL: 성공 경로는 UPDATE 한 문장뿐이고 어떤 SQL 에도 for update/for share 가 없다. 진단 SELECT 도 락 절이 없다")
    void sqlHasNoLockClauses() throws Exception {
        UUID id = comment(HUMAN, null, null, "ACTIVE", T0.plusSeconds(1));
        SqlRecorder.clear();
        del(id).andExpect(status().isNoContent());
        List<String> ok = SqlRecorder.statements().stream().map(s -> s.replaceAll("\\s+", " ").toLowerCase()).toList();
        assertThat(ok).hasSize(1);
        assertThat(ok.get(0)).startsWith("update comments set status = 'deleted'").doesNotContain("for update").doesNotContain("for share");
        SqlRecorder.clear();
        del(UUID.randomUUID()).andExpect(status().isNotFound());
        assertThat(SqlRecorder.statements()).hasSize(2).noneMatch(s -> s.toLowerCase().contains(" for "));
    }

    @Test
    @DisplayName("삭제 뒤 읽기 API: 원댓글은 자리표시자로 남고(body null·작성자 유지·canDelete false), replyCount·threadCounts 는 유지, commentCounts 는 감소, 답글의 replyToAuthor 유지")
    void readApisAfterDelete() throws Exception {
        UUID root = comment(HUMAN, null, null, "ACTIVE", T0.plusSeconds(1));
        comment(AI, root, root, "ACTIVE", T0.plusSeconds(2));
        del(root).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].root.id").value(root.toString()))
                .andExpect(jsonPath("$.items[0].root.status").value("DELETED"))
                .andExpect(jsonPath("$.items[0].root.body").doesNotExist())
                .andExpect(jsonPath("$.items[0].root.author.id").value(HUMAN.toString()))
                .andExpect(jsonPath("$.items[0].root.canDelete").value(false))
                .andExpect(jsonPath("$.items[0].replyCount").value(1))
                .andExpect(jsonPath("$.items[0].replies[0].replyToAuthor.id").value(HUMAN.toString()));
        mvc.perform(get("/api/v1/posts/" + POST_1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.commentCounts.total").value(1))
                .andExpect(jsonPath("$.threadCounts.all").value(1));
    }

    @Test
    @DisplayName("삭제된 원댓글 아래라도 직접 부모가 ACTIVE 인 답글에는 새 답글을 달 수 있다(계약은 직접 부모만 검사)")
    void canReplyUnderDeletedRootViaActiveParent() throws Exception {
        UUID root = comment(HUMAN, null, null, "ACTIVE", T0.plusSeconds(1));
        UUID child = comment(AI, root, root, "ACTIVE", T0.plusSeconds(2));
        del(root).andExpect(status().isNoContent());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/posts/" + POST_1 + "/comments")
                        .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"계속\",\"replyToCommentId\":\"" + child + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.comment.rootCommentId").value(root.toString()));
    }
}
