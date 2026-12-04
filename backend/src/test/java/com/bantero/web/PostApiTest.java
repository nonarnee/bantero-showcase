package com.bantero.web;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.POST_2;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import com.bantero.support.SqlRecorder;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /api/v1/posts/{postId} (계약 §3.1, §2 오류 형식). 실제 PostgreSQL 위에서 HTTP 계층부터 시험한다.
 * 기본 프로파일은 보안 체인(ADR 0014, 계약 §7 개정 R1)이 공개 읽기 목록 밖의 익명 요청을 401 로 막는다. 목록 밖 경로의 오류 형식(400·404·405·500)은
 * 시험용 인증 사용자({@link #AUTHENTICATED})로 체인을 통과시켜 그대로 검증한다(계약 R8: 기대값 이관, 검증 보존).
 */
@AutoConfigureMockMvc
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
@Import(PostApiTest.BoomController.class)
class PostApiTest extends DatabaseTest {

    @RestController
    static class BoomController {
        @GetMapping("/api/v1/_test/boom")
        String boom() {
            throw new IllegalStateException("비밀 내부 정보 SELECT * FROM secret");
        }

        @GetMapping("/api/v1/_test/db-error")
        String dbError() {
            throw new RuntimeException("insert failed", new java.sql.SQLException(
                    "ERROR: Failing row contains (SENTINEL-댓글본문)", "23514"));
        }
    }

    /** 보안 체인만 통과시키는 시험용 인증 사용자. actor 는 없다(SessionCurrentUserProvider 그대로). */
    private static final RequestPostProcessor AUTHENTICATED = user("security-test-user");

    @Autowired MockMvc mvc;

    @BeforeEach
    void seed() {
        db.baseline();
        SqlRecorder.clear();
    }

    private UUID comment(UUID postId, UUID author, UUID root, UUID replyTo, String status) {
        boolean deleted = "DELETED".equals(status);
        return db.comment(UUID.randomUUID(), postId, author, root, replyTo, deleted ? null : "본문", status,
                T0.plusSeconds(1), deleted ? T0.plusSeconds(60) : null, null);
    }

    @Test
    @DisplayName("200: 게시글 필드와 작성자, source 없음(null), 개별 필드 이름이 계약과 같다")
    void returnsPostShape() throws Exception {
        mvc.perform(get("/api/v1/posts/" + POST_1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(POST_1.toString()))
                .andExpect(jsonPath("$.title").value("t"))
                .andExpect(jsonPath("$.category").value("c"))
                .andExpect(jsonPath("$.body").value("b"))
                .andExpect(jsonPath("$.isSample").value(false))
                .andExpect(jsonPath("$.author.id").value(HUMAN.toString()))
                .andExpect(jsonPath("$.author.name").value("주말감자"))
                .andExpect(jsonPath("$.author.kind").value("HUMAN"))
                .andExpect(jsonPath("$.author.avatarUrl").value((Object) null))
                .andExpect(jsonPath("$.source").value((Object) null))
                .andExpect(jsonPath("$.createdAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.commentCounts.total").value(0))
                .andExpect(jsonPath("$.threadCounts.all").value(0));
    }

    @Test
    @DisplayName("200: source 컬럼에 값이 있어도 2단계 응답의 source 는 항상 null 이다")
    void sourceIsAlwaysNullInStage2() throws Exception {
        jdbc.sql("update posts set source_label = '기사', source_summary = '요약', is_sample = true where id = :id")
                .param("id", POST_2).update();
        mvc.perform(get("/api/v1/posts/" + POST_2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value((Object) null))
                .andExpect(jsonPath("$.isSample").value(true));
    }

    @Test
    @DisplayName("200: commentCounts 는 삭제되지 않은 모든 댓글, threadCounts 는 삭제된 원댓글을 포함한 원댓글 수다")
    void countsFollowContract() throws Exception {
        UUID rootHuman = comment(POST_1, HUMAN, null, null, "ACTIVE");
        UUID rootAi = comment(POST_1, AI, null, null, "ACTIVE");
        comment(POST_1, AI, null, null, "DELETED");
        comment(POST_1, HUMAN, null, null, "DELETED");
        comment(POST_1, AI, rootHuman, rootHuman, "ACTIVE");
        comment(POST_1, HUMAN, rootHuman, rootHuman, "ACTIVE");
        comment(POST_1, HUMAN, rootAi, rootAi, "DELETED");
        // 다른 게시글의 댓글은 세지 않는다.
        comment(POST_2, HUMAN, null, null, "ACTIVE");

        // 삭제되지 않은 댓글: 사람 = rootHuman + 답글(사람) = 2, AI = rootAi + 답글(AI) = 2. 삭제된 AI 원댓글·삭제된 사람 답글은 제외.
        mvc.perform(get("/api/v1/posts/" + POST_1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.commentCounts.human").value(2))
                .andExpect(jsonPath("$.commentCounts.ai").value(2))
                .andExpect(jsonPath("$.commentCounts.total").value(4))
                // 원댓글: 사람 2(삭제된 1 포함), AI 2(삭제된 1 포함)(삭제된 것 포함). 답글은 세지 않는다.
                .andExpect(jsonPath("$.threadCounts.all").value(4))
                .andExpect(jsonPath("$.threadCounts.human").value(2))
                .andExpect(jsonPath("$.threadCounts.ai").value(2));
    }

    @Test
    @DisplayName("200: 조회는 SELECT 3개(게시글+작성자 join, 집계 2개)이며 쓰기 문장이 없다")
    void issuesOnlyThreeSelects() throws Exception {
        comment(POST_1, HUMAN, null, null, "ACTIVE");
        SqlRecorder.clear();
        mvc.perform(get("/api/v1/posts/" + POST_1)).andExpect(status().isOk());
        assertThat(SqlRecorder.statements()).hasSize(3).allMatch(q -> q.startsWith("select"));
    }

    @Test
    @DisplayName("200: AI 가 쓴 게시글은 author.kind 가 AI 로 나온다")
    void aiAuthoredPost() throws Exception {
        jdbc.sql("update posts set author_id = :a where id = :id").param("a", AI).param("id", POST_2).update();
        mvc.perform(get("/api/v1/posts/" + POST_2))
                .andExpect(jsonPath("$.author.kind").value("AI"))
                .andExpect(jsonPath("$.author.name").value("나사"));
    }

    @Test
    @DisplayName("404 POST_NOT_FOUND: 없는 게시글. 오류 본문의 requestId 가 응답 헤더와 같다")
    void missingPostIs404() throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/posts/" + UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("POST_NOT_FOUND"))
                .andExpect(jsonPath("$.error.message").isString())
                .andExpect(jsonPath("$.error.fieldErrors").isArray())
                .andReturn();
        String header = result.getResponse().getHeader(RequestIdFilter.HEADER);
        assertThat(header).isNotBlank();
        mvc.perform(get("/api/v1/posts/" + UUID.randomUUID())).andExpect(jsonPath("$.error.requestId").isString());
        assertThat(result.getResponse().getContentAsString()).contains("\"requestId\":\"" + header + "\"");
    }

    @Test
    @DisplayName("UUID 가 아닌 경로 값: 익명은 공개 목록 밖이라 401(PR-1(a) 이관, 기존 400), 체인을 통과한 사용자는 400 VALIDATION_ERROR. 입력 값은 응답에 되돌리지 않는다")
    void malformedIdIs401ForAnonymousAnd400Behind() throws Exception {
        MvcResult anonymous = mvc.perform(get("/api/v1/posts/not-a-uuid-<script>"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"))
                .andReturn();
        assertThat(anonymous.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("script");
        MvcResult result = mvc.perform(get("/api/v1/posts/not-a-uuid-<script>").with(AUTHENTICATED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("script");
    }

    @Test
    @DisplayName("requestId 는 서버가 요청마다 새로 만든다: 클라이언트가 보낸 X-Request-Id 는 무시한다")
    void clientRequestIdIsIgnored() throws Exception {
        MvcResult a = mvc.perform(get("/api/v1/posts/" + POST_1).header("X-Request-Id", "attacker\nforged")).andReturn();
        MvcResult b = mvc.perform(get("/api/v1/posts/" + POST_1)).andReturn();
        String idA = a.getResponse().getHeader(RequestIdFilter.HEADER);
        assertThat(idA).isNotEqualTo("attacker\nforged").isNotEqualTo(b.getResponse().getHeader(RequestIdFilter.HEADER));
        UUID.fromString(idA);
    }

    @Test
    @DisplayName("없는 경로·허용되지 않는 메서드: 익명은 401(PR-1(a) 이관, 기존 404·405). 체인을 통과하면 404·405 도 같은 오류 형식이다")
    void springWebErrorsUseSameFormat() throws Exception {
        mvc.perform(get("/api/v1/nothing")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.error.requestId").isString());
        mvc.perform(post("/api/v1/posts/" + POST_1)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        mvc.perform(get("/api/v1/nothing").with(AUTHENTICATED)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.error.requestId").isString());
        mvc.perform(post("/api/v1/posts/" + POST_1).with(AUTHENTICATED).with(csrf())).andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    @DisplayName("500 로그에 응답과 같은 requestId 가 찍힌다")
    void requestIdAppearsInServerLog(org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/_test/boom").with(AUTHENTICATED)).andReturn();
        String id = result.getResponse().getHeader(RequestIdFilter.HEADER);
        assertThat(output.getOut() + output.getErr()).contains("[" + id + "]");
    }

    @Test
    @DisplayName("500 INTERNAL_ERROR: 예상하지 못한 예외의 메시지·스택은 응답에 나가지 않는다")
    void unexpectedErrorHidesDetails() throws Exception {
        // 시험 전용 경로는 공개 목록 밖이다: 익명은 컨트롤러에 닿지 않고 401(PR-1(a) 이관).
        mvc.perform(get("/api/v1/_test/boom")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        MvcResult result = mvc.perform(get("/api/v1/_test/boom").with(AUTHENTICATED))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.error.requestId").isString())
                .andReturn();
        String body = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("secret").doesNotContain("IllegalStateException").doesNotContain("at com.");
    }

    @Test
    @DisplayName("500 로그: DB 오류 메시지(행 값에 본문 포함 가능)는 남기지 않고 클래스·SQLState·앱 코드 위치만 남긴다")
    void serverLogOmitsExceptionMessages(org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        mvc.perform(get("/api/v1/_test/db-error").with(AUTHENTICATED)).andExpect(status().isInternalServerError());
        mvc.perform(get("/api/v1/_test/boom").with(AUTHENTICATED)).andExpect(status().isInternalServerError());
        String log = output.getOut() + output.getErr();
        assertThat(log).doesNotContain("SENTINEL").doesNotContain("Failing row").doesNotContain("secret");
        assertThat(log).contains("java.sql.SQLException[SQLState=23514]").contains("PostApiTest$BoomController.dbError");
    }
}
