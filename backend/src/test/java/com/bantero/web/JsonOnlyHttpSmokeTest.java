package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.seed.LocalSeeder;
import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;

/**
 * 쓰기 API 는 JSON 전용이다(실제 HTTP, local: 요청이 컨트롤러까지 갈 수 있다).
 * form·multipart 는 크기·길이 표기(Content-Length·chunked)와 무관하게 본문 파싱 전에 415 이고, 어떤 경우에도 DB 를 바꾸지 않는다.
 * 3MB chunked form 은 이전에 Tomcat 파라미터 파서가 크기 상한 래퍼를 우회해 읽다가 500 을 냈다.
 */
@ActiveProfiles("local")
class JsonOnlyHttpSmokeTest extends HttpSmokeTest {

    private static final int LIMIT = 16 * 1024;
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String MULTIPART = "multipart/form-data; boundary=x";

    @Autowired LocalSeeder seeder;

    private String path;
    private long commentsBefore;

    @BeforeEach
    void seed() {
        seeder.seed();
        UUID postId = jdbc.sql("select id from posts").query(UUID.class).single();
        path = "/api/v1/posts/" + postId + "/comments";
        commentsBefore = count("comments");
    }

    private static Map<String, String> headers(String contentType) {
        Map<String, String> h = new LinkedHashMap<>();
        if (contentType != null) {
            h.put("Content-Type", contentType);
        }
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    private static String multipart(int valueBytes) {
        return "--x\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n" + "x".repeat(valueBytes) + "\r\n--x--\r\n";
    }

    private void assertUnsupported(Response r) {
        assertThat(r.status()).isEqualTo(415);
        assertThat(r.body()).contains("\"code\":\"UNSUPPORTED_MEDIA_TYPE\"").contains("\"requestId\"");
        assertThat(r.reachedApp()).isTrue();
        assertThat(r.body()).doesNotContain("Exception").doesNotContain("InvalidParameter");
    }

    private void assertNoWrite() {
        assertThat(count("comments")).isEqualTo(commentsBefore);
        assertThat(count("idempotency_requests")).isZero();
    }

    private void assertServerAlive() throws Exception {
        assertThat(http.send("GET", "/api/v1/posts/" + UUID.randomUUID()).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("JSON 정상 요청은 201 이다(Content-Type 표기 변형 포함)")
    void jsonAccepted() throws Exception {
        for (String type : List.of("application/json", "application/json; charset=UTF-8", "Application/JSON")) {
            assertThat(http.send("POST", path, headers(type), "{\"body\":\"정상 " + type.length() + "\"}").status()).as(type).isEqualTo(201);
        }
        assertThat(count("comments")).isEqualTo(commentsBefore + 3);
    }

    @Test
    @DisplayName("작은 form 은 Content-Length 로도 chunked 로도 415 이다")
    void smallForm() throws Exception {
        assertUnsupported(http.send("POST", path, headers(FORM), "body=hello"));
        assertUnsupported(http.sendChunked("POST", path, headers(FORM), List.of("body=", "hello")));
        assertNoWrite();
    }

    @Test
    @DisplayName("큰 chunked form(3MB)은 500 이 아니라 415 이고 서버는 계속 정상이다")
    void largeChunkedForm() throws Exception {
        assertUnsupported(http.sendChunked("POST", path, headers(FORM), List.of("a=" + "x".repeat(3 * 1024 * 1024))));
        assertNoWrite();
        assertServerAlive();
    }

    @Test
    @DisplayName("크기 상한 이하(1KB)·상한 직후·Tomcat form 한도 아래(1MB)의 chunked form 도 415 다(래퍼를 우회해 읽히지 않는다)")
    void chunkedFormAtSeveralSizes() throws Exception {
        for (int bytes : new int[] {1024, LIMIT + 1, 1024 * 1024}) {
            assertUnsupported(http.sendChunked("POST", path, headers(FORM), List.of("a=" + "x".repeat(bytes))));
        }
        assertNoWrite();
    }

    @Test
    @DisplayName("Content-Length 로 선언한 큰 form(3MB)도 타입이 우선이라 415 다(이전에는 413)")
    void largeDeclaredForm() throws Exception {
        assertUnsupported(http.send("POST", path, headers(FORM), "a=" + "x".repeat(3 * 1024 * 1024)));
        assertNoWrite();
        assertServerAlive();
    }

    @Test
    @DisplayName("multipart 는 작은 것·큰 것(3MB), Content-Length·chunked 모두 415 다")
    void multipartRejected() throws Exception {
        assertUnsupported(http.send("POST", path, headers(MULTIPART), multipart(10)));
        assertUnsupported(http.sendChunked("POST", path, headers(MULTIPART), List.of(multipart(10))));
        assertUnsupported(http.send("POST", path, headers(MULTIPART), multipart(3 * 1024 * 1024)));
        assertUnsupported(http.sendChunked("POST", path, headers(MULTIPART), List.of(multipart(3 * 1024 * 1024))));
        assertNoWrite();
        assertServerAlive();
    }

    @Test
    @DisplayName("JSON 이 상한(16 KiB)을 넘으면 413 이다: Content-Length·chunked 모두(기존 동작 유지)")
    void jsonOverLimitStill413() throws Exception {
        String base = "{\"body\":\"크기\"}";
        String padded = base + " ".repeat(LIMIT + 1 - base.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        Response declared = http.send("POST", path, headers("application/json"), padded);
        assertThat(declared.status()).isEqualTo(413);
        assertThat(declared.body()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"");
        Response chunked = http.sendChunked("POST", path, headers("application/json"), List.of(base, " ".repeat(LIMIT + 10)));
        assertThat(chunked.status()).isEqualTo(413);
        assertThat(chunked.body()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"");
        assertNoWrite();
    }

    @Test
    @DisplayName("그 밖의 거절: text/plain·xml·json5·+json·와일드카드·잘못된 charset·본문 있는 타입 없음·타입이 둘인 요청은 모두 415 다")
    void otherTypesRejected() throws Exception {
        for (String type : new String[] {"text/plain", "text/plain;charset=UTF-8", "application/xml", "application/json5", "application/vnd.api+json",
                "application/*", "application/json; charset=bogus"}) {
            assertUnsupported(http.send("POST", path, headers(type), "{\"body\":\"x\"}"));
        }
        assertUnsupported(http.send("POST", path, headers(null), "{\"body\":\"x\"}")); // Content-Type 없음
        assertUnsupported(http.sendChunked("POST", path, headers(null), List.of("{\"body\":", "\"x\"}"))); // 타입 없는 chunked
        Map<String, String> two = headers("application/json");
        two.put("content-type", FORM); // 대소문자만 다른 이름으로 헤더를 둘 보낸다
        assertUnsupported(http.send("POST", path, two, "{\"body\":\"x\"}"));
        assertNoWrite();
    }

    @Test
    @DisplayName("DELETE: 본문·Content-Type 이 없으면 통과(없는 댓글 404), form 본문은 415(Content-Length·chunked)")
    void deleteRules() throws Exception {
        String target = "/api/v1/comments/" + UUID.randomUUID();
        assertThat(http.send("DELETE", target).status()).isEqualTo(404);
        assertUnsupported(http.send("DELETE", target, Map.of("Content-Type", FORM), "a=1"));
        assertUnsupported(http.sendChunked("DELETE", target, Map.of("Content-Type", FORM), List.of("a=" + "x".repeat(20 * 1024))));
        assertNoWrite();
    }
}
