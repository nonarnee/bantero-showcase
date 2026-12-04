package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.seed.LocalSeeder;
import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import java.util.ArrayList;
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
 * 요청 크기 상한을 실제 HTTP 로 확인한다(local: 개발 사용자가 있어 요청이 컨트롤러까지 갈 수 있다).
 * 큰 본문은 서버가 응답 뒤 삼키는 한도(Tomcat maxSwallowSize 2MB)를 넘으면 클라이언트가 413 을 읽기 전에 연결이 끊길 수 있어,
 * 그 크기에서는 "413 또는 연결 종료 + DB 불변"만 단언한다.
 */
@ActiveProfiles("local")
class RequestSizeLimitHttpSmokeTest extends HttpSmokeTest {

    private static final int LIMIT = 16 * 1024;
    private static final String VITE = "http://localhost:5173";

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

    private static Map<String, String> json() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json");
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    /** 유효한 JSON 뒤에 공백을 붙여 정확히 bytes 바이트로 만든다(JSON 은 뒤쪽 공백을 허용한다). */
    private static String jsonOfSize(int bytes) {
        String base = "{\"body\":\"크기 시험\"}";
        int baseBytes = base.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        return base + " ".repeat(bytes - baseBytes);
    }

    private void assertNoWrite() {
        assertThat(count("comments")).isEqualTo(commentsBefore);
        assertThat(count("idempotency_requests")).isZero();
    }

    private void assertTooLarge(Response r) {
        assertThat(r.status()).isEqualTo(413);
        assertThat(r.body()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"").contains("\"requestId\"");
        assertThat(r.reachedApp()).isTrue();
    }

    @Test
    @DisplayName("경계: 정확히 16 KiB 는 201 로 등록되고, 16 KiB + 1 바이트는 413 이다(DB 불변)")
    void boundary() throws Exception {
        assertThat(http.send("POST", path, json(), jsonOfSize(LIMIT)).status()).isEqualTo(201);
        assertThat(count("comments")).isEqualTo(commentsBefore + 1);
        Response over = http.send("POST", path, json(), jsonOfSize(LIMIT + 1));
        assertTooLarge(over);
        assertThat(count("comments")).isEqualTo(commentsBefore + 1);
    }

    @Test
    @DisplayName("정상 최악 요청(1,000 코드 포인트 전부 이모지 이스케이프, 약 12KB)은 201 이다")
    void worstCaseLegitimateRequest() throws Exception {
        String escaped = "\\ud83d\\ude00".repeat(1000);
        Response r = http.send("POST", path, json(), "{\"body\":\"" + escaped + "\"}");
        assertThat(r.status()).isEqualTo(201);
        assertThat(escaped.length()).isGreaterThan(11_000).isLessThan(LIMIT);
    }

    @Test
    @DisplayName("Content-Length 가 1MB 이면 본문을 읽지 않고 413 이다(본문 형식·requestId, 서버는 계속 정상)")
    void declaredLengthOverLimit() throws Exception {
        Response r = http.send("POST", path, json(), jsonOfSize(1024 * 1024));
        assertTooLarge(r);
        assertNoWrite();
        assertThat(http.send("GET", "/api/v1/posts/" + UUID.randomUUID()).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("chunked 로 상한을 넘기면 413 PAYLOAD_TOO_LARGE 이고(400 이 아님), 상한 이하 chunked 는 201 이다")
    void chunked() throws Exception {
        List<String> over = new ArrayList<>(List.of("{\"body\":\"청크\"}"));
        for (int i = 0; i < 20; i++) {
            over.add(" ".repeat(1024));
        }
        assertTooLarge(http.sendChunked("POST", path, json(), over));
        assertNoWrite();

        Response ok = http.sendChunked("POST", path, json(), List.of("{\"body\":", "\"청크 정상\"}"));
        assertThat(ok.status()).isEqualTo(201);
    }

    @Test
    @DisplayName("DELETE 에 상한을 넘는 Content-Length 를 실으면 413 이다(chunked 는 DELETE 핸들러가 본문을 읽지 않아 세어지지 않고 정상 처리된다)")
    void deleteWithLargeBody() throws Exception {
        UUID id = UUID.randomUUID();
        assertTooLarge(http.send("DELETE", "/api/v1/comments/" + id, Map.of("Content-Type", "application/json"), " ".repeat(LIMIT + 1)));
        Response chunked = http.sendChunked("DELETE", "/api/v1/comments/" + id, Map.of("Content-Type", "application/json"), List.of(" ".repeat(LIMIT + 1)));
        assertThat(chunked.status()).isEqualTo(404); // 없는 댓글: 본문은 앱이 읽지 않았다
        assertNoWrite();
    }

    @Test
    @DisplayName("수십 MB 를 보내도 서버가 죽지 않고 DB 는 불변이다(413 또는 연결 종료)")
    void hugeBody() throws Exception {
        Response r = http.send("POST", path, json(), jsonOfSize(50 * 1024 * 1024));
        assertThat(r.status()).isIn(413, -1);
        assertNoWrite();
        assertThat(http.send("GET", "/api/v1/posts/" + UUID.randomUUID()).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("거짓 Content-Length(작게 선언하고 더 보냄)는 성공하지 않고 서버는 정상이다")
    void lyingContentLength() throws Exception {
        Map<String, String> h = json();
        h.put("Content-Length", "5");
        Response r = http.send("POST", path, h, jsonOfSize(LIMIT * 2));
        assertThat(r.is2xx()).isFalse();
        assertNoWrite();
        assertThat(http.send("GET", "/api/v1/posts/" + UUID.randomUUID()).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("큰 form·multipart 는 JSON 전용 필터가 415 로 먼저 거절한다(상세는 JsonOnlyHttpSmokeTest). 413 응답의 CORS 헤더 유무는 관찰")
    void observeFormAndCors() throws Exception {
        String form = "a=" + "x".repeat(3 * 1024 * 1024);
        Map<String, String> formHeaders = new LinkedHashMap<>();
        formHeaders.put("Content-Type", "application/x-www-form-urlencoded");
        Response formResponse = http.send("POST", path, formHeaders, form);
        Map<String, String> multipartHeaders = new LinkedHashMap<>();
        multipartHeaders.put("Content-Type", "multipart/form-data; boundary=x");
        Response multipartResponse = http.send("POST", path, multipartHeaders,
                "--x\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n" + "x".repeat(3 * 1024 * 1024) + "\r\n--x--\r\n");
        Map<String, String> chunkedForm = new LinkedHashMap<>(formHeaders);
        Response chunkedFormResponse = http.sendChunked("POST", path, chunkedForm, List.of(form));
        Map<String, String> originHeaders = json();
        originHeaders.put("Origin", VITE);
        Response cors = http.send("POST", path, originHeaders, jsonOfSize(LIMIT + 1));
        System.out.printf("%n크기 상한 관찰: form 3MB=%d, multipart 3MB=%d, chunked form 3MB=%d, 413 의 ACAO=%s%n",
                formResponse.status(), multipartResponse.status(), chunkedFormResponse.status(), cors.header("Access-Control-Allow-Origin"));
        assertThat(chunkedFormResponse.status()).isEqualTo(415); // 이전 500
        assertThat(formResponse.status()).isEqualTo(415); // 이전 413
        assertThat(multipartResponse.status()).isEqualTo(415); // 이전 413
        assertThat(cors.status()).isEqualTo(413);
        assertNoWrite();
    }

    @Test
    @DisplayName("chunked multipart·DELETE 의 chunked form·잘못된 charset 은 모두 415 다(JSON 전용 필터가 본문을 읽기 전에 거절)")
    void observeOtherBypassCandidates() throws Exception {
        Map<String, String> multipart = new LinkedHashMap<>();
        multipart.put("Content-Type", "multipart/form-data; boundary=x");
        String part = "--x\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n" + "x".repeat(3 * 1024 * 1024) + "\r\n--x--\r\n";
        Response chunkedMultipart = http.sendChunked("POST", path, multipart, List.of(part));
        Map<String, String> form = new LinkedHashMap<>();
        form.put("Content-Type", "application/x-www-form-urlencoded");
        Response deleteForm = http.sendChunked("DELETE", "/api/v1/comments/" + UUID.randomUUID(), form, List.of("a=" + "x".repeat(20 * 1024)));
        Map<String, String> bogus = json();
        bogus.put("Content-Type", "application/json; charset=bogus");
        Response bogusCharset = http.send("POST", path, bogus, "{\"body\":\"x\"}");
        System.out.printf("%n크기 상한 추가 관찰: chunked multipart 3MB=%d, DELETE chunked form 20KB=%d, charset=bogus=%d%n",
                chunkedMultipart.status(), deleteForm.status(), bogusCharset.status());
        assertThat(chunkedMultipart.status()).isEqualTo(415);
        assertThat(deleteForm.status()).isEqualTo(415);
        assertThat(bogusCharset.status()).isEqualTo(415);
        assertNoWrite();
    }
}
