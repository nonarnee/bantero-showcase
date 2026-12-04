package com.bantero.comment;

import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.util.LinkedHashMap;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 악성 HTML 문자열 댓글의 서버 동작 회귀 시험(IMPLEMENTATION-v01 §11 "악성 HTML 댓글", CEO 2026-11-14).
 * 서버는 본문을 {@link CommentBody#normalize} 규칙(앞뒤 공백 제거·줄바꿈 정규화)만 적용한 텍스트로 저장·반환한다.
 * HTML 특수문자(< > & " ')는 서버가 변형하거나 이스케이프하지 않는다(표시 단계의 이스케이프는 프런트가 JSX 텍스트 렌더링으로 처리).
 * 이 시험은 기존 동작을 확인할 뿐 운영 코드나 이스케이프 정책을 바꾸지 않는다. 브라우저에서의 스크립트 실행 여부를 검증하지 않는다.
 */
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(properties = "bantero.dev-user.id=00000000-0000-0000-0000-0000000000a1")
class CommentMaliciousHtmlTest extends DatabaseTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    /** 입력 → 정규화 규칙을 적용한 기대값(앞뒤 공백 제거, CRLF·CR 을 LF 로). 그 밖의 문자는 그대로. */
    private record Payload(String raw, String expected) {}

    private static final List<Payload> PAYLOADS = List.of(
            new Payload("<script>alert(1)</script>", "<script>alert(1)</script>"),
            new Payload("<img src=x onerror=alert(1)>", "<img src=x onerror=alert(1)>"),
            new Payload("  <b onmouseover=\"alert('x')\">&lt;&amp; \"q\" 'a' </b>\r\n<iframe src=javascript:alert(1)></iframe>  ",
                    "<b onmouseover=\"alert('x')\">&lt;&amp; \"q\" 'a' </b>\n<iframe src=javascript:alert(1)></iframe>"));

    @BeforeEach
    void seed() {
        db.baseline();
    }

    private String create(String raw, UUID replyTo) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("body", raw);
        request.put("replyToCommentId", replyTo == null ? null : replyTo.toString());
        return mvc.perform(post("/api/v1/posts/" + POST_1 + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    private String dbBody(UUID id) {
        return jdbc.sql("select body from comments where id = :id").param("id", id).query(String.class).single();
    }

    @Test
    @DisplayName("악성 HTML 원댓글: 등록 응답·목록 조회·DB 저장값이 정규화한 텍스트와 같고 HTML 특수문자는 변형되지 않는다")
    void maliciousRootIsStoredAndReturnedAsText() throws Exception {
        for (Payload p : PAYLOADS) {
            JsonNode created = json.readTree(create(p.raw(), null)).path("comment");
            UUID id = UUID.fromString(created.path("id").asString());
            assertThat(created.path("body").asString()).as("등록 응답").isEqualTo(p.expected());
            assertThat(dbBody(id)).as("DB 저장값").isEqualTo(p.expected());

            String listing = mvc.perform(get("/api/v1/posts/" + POST_1 + "/threads")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            JsonNode found = null;
            for (JsonNode item : json.readTree(listing).path("items")) {
                if (id.toString().equals(item.path("root").path("id").asString())) {
                    found = item.path("root");
                }
            }
            assertThat(found).as("목록에 등록한 원댓글이 있다").isNotNull();
            assertThat(found.path("body").asString()).as("목록 조회 응답").isEqualTo(p.expected());
        }
    }

    @Test
    @DisplayName("악성 HTML 답글: 등록 응답·답글 조회·DB 저장값이 정규화한 텍스트와 같다")
    void maliciousReplyIsStoredAndReturnedAsText() throws Exception {
        UUID root = UUID.fromString(json.readTree(create("원댓글", null)).path("comment").path("id").asString());
        for (Payload p : PAYLOADS) {
            JsonNode created = json.readTree(create(p.raw(), root)).path("comment");
            UUID id = UUID.fromString(created.path("id").asString());
            assertThat(created.path("body").asString()).as("등록 응답").isEqualTo(p.expected());
            assertThat(dbBody(id)).as("DB 저장값").isEqualTo(p.expected());
        }
        String listing = mvc.perform(get("/api/v1/comments/" + root + "/replies")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<String> bodies = json.readTree(listing).path("items").valueStream().map(n -> n.path("body").asString()).toList();
        assertThat(bodies).as("답글 조회 응답").containsAll(PAYLOADS.stream().map(Payload::expected).toList());
    }

    @Test
    @DisplayName("응답 JSON 은 HTML 특수문자를 엔티티로 바꾸지 않는다(서버 측 이스케이프 없음)")
    void responseDoesNotHtmlEscape() throws Exception {
        String res = create("<script>alert(1)</script> & \"q\"", null);
        assertThat(res).doesNotContain("&lt;").doesNotContain("&amp;").doesNotContain("&quot;").doesNotContain("&#");
        assertThat(json.readTree(res).path("comment").path("body").asString()).isEqualTo("<script>alert(1)</script> & \"q\"");
    }
}
