package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.seed.LocalSeeder;
import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.test.context.ActiveProfiles;

/**
 * local 프로파일을 실제 서버로 띄워 확인한다: 루프백 바인딩, 시드, POST→GET→DELETE 왕복, CORS, 교차 출처 단순 요청 방어.
 * 상태·헤더 관찰이 목적인 항목(405·415·404 의 CORS 헤더, /error)은 출력으로 남기고 계약 §7 에 기록한다.
 */
@ActiveProfiles("local")
class LocalHttpSmokeTest extends HttpSmokeTest {

    private static final String VITE = "http://localhost:5173";

    @Autowired LocalSeeder seeder;
    @Autowired ServerProperties serverProperties;

    private UUID postId;

    @BeforeEach
    void seed() {
        seeder.seed();
        postId = jdbc.sql("select id from posts").query(UUID.class).single();
    }

    private static Map<String, String> json(UUID key) {
        return Map.of("Content-Type", "application/json", "Idempotency-Key", key.toString());
    }

    private static String body(String text) {
        return "{\"body\":\"" + text + "\"}";
    }

    @Test
    @DisplayName("서버는 루프백 주소에만 바인딩하도록 설정돼 있고 127.0.0.1 로 접속된다")
    void bindsToLoopback() throws Exception {
        assertThat(serverProperties.getAddress().getHostAddress()).isEqualTo("127.0.0.1");
        assertThat(http.send("GET", "/api/v1/posts/" + postId).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("실제 HTTP 왕복: POST 201 → 같은 키 재전송 200(같은 본문) → GET 에 보임 → DELETE 204 → 재삭제 204 → GET 에서 삭제 표시")
    void roundTrip() throws Exception {
        UUID key = UUID.randomUUID();
        String path = "/api/v1/posts/" + postId + "/comments";
        long before = count("comments");

        Response created = http.send("POST", path, json(key), body("왕복 시험 댓글"));
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.reachedApp()).isTrue();
        assertThat(created.body()).contains("왕복 시험 댓글");

        Response replay = http.send("POST", path, json(key), body("왕복 시험 댓글"));
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.body()).isEqualTo(created.body());
        assertThat(count("comments")).isEqualTo(before + 1);

        assertThat(http.send("POST", path, json(key), body("다른 본문")).status()).isEqualTo(409);

        Response threads = http.send("GET", "/api/v1/posts/" + postId + "/threads?limit=50");
        assertThat(threads.status()).isEqualTo(200);
        assertThat(threads.body()).contains("왕복 시험 댓글");

        UUID commentId = jdbc.sql("select id from comments where body = '왕복 시험 댓글'").query(UUID.class).single();
        assertThat(http.send("DELETE", "/api/v1/comments/" + commentId).status()).isEqualTo(204);
        assertThat(http.send("DELETE", "/api/v1/comments/" + commentId).status()).isEqualTo(204);
        assertThat(jdbc.sql("select status from comments where id = :id").param("id", commentId).query(String.class).single())
                .isEqualTo("DELETED");
        assertThat(http.send("GET", "/api/v1/posts/" + postId + "/threads?limit=50").body()).doesNotContain("왕복 시험 댓글");
    }

    @Test
    @DisplayName("교차 출처 단순 요청(text/plain·form·Content-Type 없음·multipart)은 local 에서도 2xx 가 아니고 DB 를 바꾸지 않는다")
    void simpleCrossOriginRequestsDoNotWrite() throws Exception {
        String path = "/api/v1/posts/" + postId + "/comments";
        long before = count("comments");
        Map<String, String> contentTypes = new LinkedHashMap<>();
        contentTypes.put("text/plain", "text/plain");
        contentTypes.put("text/plain;charset=UTF-8", "text/plain;charset=UTF-8");
        contentTypes.put("form", "application/x-www-form-urlencoded");
        contentTypes.put("multipart", "multipart/form-data; boundary=x");
        contentTypes.put("Content-Type 없음", null);
        StringBuilder observed = new StringBuilder("\n단순 요청 관찰(상태 / ACAO):\n");
        for (var e : contentTypes.entrySet()) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Origin", VITE);
            headers.put("Idempotency-Key", UUID.randomUUID().toString());
            if (e.getValue() != null) {
                headers.put("Content-Type", e.getValue());
            }
            Response r = http.send("POST", path, headers, body("단순 요청"));
            observed.append(String.format("  %-26s %-4d %s%n", e.getKey(), r.status(), r.header("Access-Control-Allow-Origin")));
            // 2xx 가 아님이 본질이고, 현재는 JSON 컨버터 때문에 전부 415 다(consumes 로 명시한 것은 아님). 이 동작이 바뀌면 바뀐 이유를 확인하게 고정한다.
            assertThat(r.status()).as(e.getKey()).isEqualTo(415);
        }
        System.out.println(observed);
        assertThat(count("comments")).isEqualTo(before);
        assertThat(count("idempotency_requests")).isZero();
    }

    @Test
    @DisplayName("CORS 실제 HTTP: 허용 origin preflight 200, 비허용 origin 의 실제 쓰기 403(DB 불변), 허용 origin 의 응답에 X-Request-Id 노출")
    void corsOverRealHttp() throws Exception {
        Response preflight = http.send("OPTIONS", "/api/v1/posts/" + postId + "/comments", Map.of(
                "Origin", VITE, "Access-Control-Request-Method", "POST",
                "Access-Control-Request-Headers", "content-type,idempotency-key"), null);
        assertThat(preflight.status()).isEqualTo(200);
        assertThat(preflight.header("Access-Control-Allow-Origin")).isEqualTo(VITE);

        long before = count("comments");
        Map<String, String> evil = new LinkedHashMap<>(json(UUID.randomUUID()));
        evil.put("Origin", "http://evil.example");
        Response blocked = http.send("POST", "/api/v1/posts/" + postId + "/comments", evil, body("교차 출처"));
        assertThat(blocked.status()).isEqualTo(403);
        assertThat(blocked.header("Access-Control-Allow-Origin")).isNull();
        assertThat(count("comments")).isEqualTo(before);

        Response get = http.send("GET", "/api/v1/posts/" + postId, Map.of("Origin", VITE), null);
        assertThat(get.status()).isEqualTo(200);
        assertThat(get.header("Access-Control-Expose-Headers")).isEqualTo(RequestIdFilter.HEADER);
        assertThat(get.header("Vary")).contains("Origin");
    }

    @Test
    @DisplayName("관찰: 405·415·404·Accept: text/plain·/error 응답의 상태와 CORS 헤더(5xx·스택트레이스 없음만 단언)")
    void observeErrorResponses() throws Exception {
        Map<String, String> origin = Map.of("Origin", VITE);
        Map<String, String> originJson = new LinkedHashMap<>(json(UUID.randomUUID()));
        originJson.put("Origin", VITE);
        Map<String, String> originText = new LinkedHashMap<>(origin);
        originText.put("Accept", "text/plain");
        Map<String, Response> responses = new LinkedHashMap<>();
        responses.put("404 없는 경로 GET", http.send("GET", "/api/v1/nothing", origin, null));
        responses.put("404 없는 게시글 GET", http.send("GET", "/api/v1/posts/" + UUID.randomUUID(), origin, null));
        responses.put("405 GET 전용 경로에 POST", http.send("POST", "/api/v1/posts/" + postId, originJson, body("x")));
        responses.put("405 POST 전용 경로에 GET", http.send("GET", "/api/v1/posts/" + postId + "/comments", origin, null));
        responses.put("415 XML 본문", http.send("POST", "/api/v1/posts/" + postId + "/comments",
                new LinkedHashMap<>(Map.of("Origin", VITE, "Content-Type", "application/xml", "Idempotency-Key", UUID.randomUUID().toString())), "<a/>"));
        responses.put("406 Accept: text/plain GET", http.send("GET", "/api/v1/posts/" + postId, originText, null));
        responses.put("400 깨진 JSON", http.send("POST", "/api/v1/posts/" + postId + "/comments", originJson, "{깨진"));
        responses.put("GET /error", http.send("GET", "/error", origin, null));
        responses.put("POST /error", http.send("POST", "/error", originJson, body("x")));

        StringBuilder observed = new StringBuilder("\n오류 응답 관찰(상태 / ACAO / X-Request-Id / 본문 앞부분):\n");
        responses.forEach((name, r) -> {
            String flat = r.body().replaceAll("\\s+", " ");
            observed.append(String.format("  %-28s %-4d %-24s %-5s %s%n", name, r.status(),
                    r.header("Access-Control-Allow-Origin"), r.reachedApp(), flat.substring(0, Math.min(90, flat.length()))));
        });
        System.out.println(observed);
        responses.forEach((name, r) -> {
            // /error 를 직접 요청하면 오류 속성이 없어 BasicErrorController 가 500(status 999)을 낸다. 본문에는 내부 정보가 없다. 계약 §7 에 기록한 관찰이며 후속 결정 대상이다.
            if (!name.endsWith("/error")) {
                assertThat(r.status()).as(name).isBetween(400, 499);
            }
            assertThat(r.body()).as(name).doesNotContain("Exception").doesNotContain("\tat ");
        });
        assertThat(responses.get("GET /error").status()).isIn(400, 404, 500);
        assertThat(count("comments")).isEqualTo(21);
    }
}
