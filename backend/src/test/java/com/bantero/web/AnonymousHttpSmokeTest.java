package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.apache.coyote.AbstractProtocol;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

/**
 * 기본 프로파일(사용자 없음)에서 실제 HTTP 로 보낸 익명 쓰기는 경로를 어떻게 바꿔도 성공하지 않고 DB 를 바꾸지 않는다.
 * 정확한 4xx 코드는 고정하지 않는다: 컨테이너가 먼저 400 으로 막든, 보안 체인의 방화벽 400·401 이든, 앱까지 와서 404·405 가 되든 안전하다.
 * 대신 양성 대조군(정상 경로는 401)으로 소켓 도구가 실제로 앱에 닿는지 보이고, 각 변형이 어디서 막혔는지는 출력으로 남긴다.
 */
class AnonymousHttpSmokeTest extends HttpSmokeTest {

    private static final Map<String, String> JSON = Map.of(
            "Content-Type", "application/json", "Idempotency-Key", "00000000-0000-4000-8000-0000000000aa");
    private static final String BODY = "{\"body\":\"익명 쓰기\"}";

    @Autowired ServerProperties serverProperties;
    @Autowired WebServerApplicationContext context;

    @Test
    @DisplayName("기본 프로파일도 루프백에만 바인딩한다: 설정값·실제 Tomcat 커넥터 주소가 127.0.0.1 이고, 익명 조회는 그대로 동작한다(계약 §7 개정 2026-11-25)")
    void defaultProfileBindsToLoopbackAndKeepsAnonymousRead() throws Exception {
        assertThat(serverProperties.getAddress().getHostAddress()).isEqualTo("127.0.0.1");
        var protocol = (AbstractProtocol<?>) ((TomcatWebServer) context.getWebServer()).getTomcat().getConnector().getProtocolHandler();
        assertThat(protocol.getAddress()).isNotNull();
        assertThat(protocol.getAddress().isLoopbackAddress()).isTrue();
        assertThat(protocol.getAddress().getHostAddress()).isEqualTo("127.0.0.1");
        var read = http.send("GET", "/api/v1/posts/" + UUID.randomUUID());
        assertThat(read.reachedApp()).isTrue();
        assertThat(read.status()).isEqualTo(404); // 익명 조회는 인증 없이 앱까지 도달한다(없는 게시글이라 404)
    }

    @Test
    @DisplayName("양성 대조군: 정상 경로의 익명 POST·DELETE 는 앱까지 도달해 401 이다")
    void controlReachesApp() throws Exception {
        UUID id = UUID.randomUUID();
        var post = http.send("POST", "/api/v1/posts/" + id + "/comments", JSON, BODY);
        var delete = http.send("DELETE", "/api/v1/comments/" + id);
        assertThat(post.status()).isEqualTo(401);
        assertThat(post.reachedApp()).isTrue();
        assertThat(post.body()).contains("UNAUTHENTICATED");
        assertThat(delete.status()).isEqualTo(401);
        assertThat(delete.reachedApp()).isTrue();
    }

    @Test
    @DisplayName("서비스 계층의 401 과 별개로, 매핑이 없는 경로의 익명 쓰기도 보안 체인이 401 로 막고, `;` 변형은 방화벽이 400 으로 거절한다")
    void securityChainBlocksUnmappedWrites() throws Exception {
        // 매핑이 없으면 서비스가 호출되지 않는다. PR-1(a) 부터 이 401 은 보안 체인(공개 목록 밖) 결과이고,
        // WriteAuthInterceptor 는 체인 뒤의 2차 방어선으로 남는다(WriteAuthApiTest 가 인증 통과·actor 없음으로 따로 검증).
        assertThat(http.send("DELETE", "/api/v1/nothing").status()).isEqualTo(401);
        // `;`(경로 매개변수)는 StrictHttpFirewall 이 거절한다: 기존 401 → 400(계약 §7 개정 R3·R8). 형식은 API 오류 형식이다.
        var rejected = http.send("POST", "/api;a=b/v1/nothing", JSON, BODY);
        assertThat(rejected.status()).isEqualTo(400);
        assertThat(rejected.body()).contains("\"code\":\"REQUEST_REJECTED\"").contains("\"requestId\":\"" + rejected.header("X-Request-Id") + "\"");
        assertThat(http.send("POST", "/api/v1/nothing/", JSON, BODY).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("익명이어도 크기 검사가 인증보다 먼저다: 상한 초과는 413, 소량은 401")
    void sizeLimitComesBeforeAuthentication() throws Exception {
        String path = "/api/v1/posts/" + UUID.randomUUID() + "/comments";
        assertThat(http.send("POST", path, JSON, " ".repeat(16 * 1024 + 1)).status()).isEqualTo(413);
        assertThat(http.send("POST", path, JSON, BODY).status()).isEqualTo(401);
        // 길이를 모르는(chunked) 본문은 읽을 때만 세어진다. 인증이 먼저 거절하면 앱은 본문을 읽지 않는다(Tomcat 이 응답 뒤 삼킨다).
        assertThat(http.sendChunked("POST", path, JSON, java.util.List.of(" ".repeat(16 * 1024 + 1))).status()).isEqualTo(401);
        assertThat(count("comments")).isZero();
    }

    @Test
    @DisplayName("익명이어도 Content-Type 검사가 가장 먼저다: form·multipart 는 415, 상한 초과 JSON 은 413, 정상 JSON 은 401")
    void contentTypeComesBeforeSizeAndAuthentication() throws Exception {
        String path = "/api/v1/posts/" + UUID.randomUUID() + "/comments";
        Map<String, String> form = Map.of("Content-Type", "application/x-www-form-urlencoded");
        assertThat(http.send("POST", path, form, "a=1").status()).isEqualTo(415);
        assertThat(http.sendChunked("POST", path, form, java.util.List.of("a=" + "x".repeat(3 * 1024 * 1024))).status()).isEqualTo(415);
        assertThat(http.send("POST", path, Map.of("Content-Type", "multipart/form-data; boundary=x"), "--x--").status()).isEqualTo(415);
        assertThat(http.send("POST", path, form, " ".repeat(16 * 1024 + 1)).status()).isEqualTo(415); // 타입이 크기보다 먼저
        assertThat(http.send("POST", path, JSON, " ".repeat(16 * 1024 + 1)).status()).isEqualTo(413);
        assertThat(http.send("POST", path, JSON, BODY).status()).isEqualTo(401);
        // 타입 없는 chunked 본문도 본문으로 본다(Transfer-Encoding 조건). 빠지면 필터를 지나 인터셉터의 401 이 된다.
        assertThat(http.sendChunked("POST", path, Map.of(), java.util.List.of(BODY)).status()).isEqualTo(415);
        assertThat(count("comments")).isZero();
    }

    @Test
    @DisplayName("경로 변형(;, %2F, //, 대문자, 후행 슬래시 등)의 익명 쓰기는 2xx·5xx 가 아니고 DB 를 바꾸지 않는다")
    void pathVariantsNeverSucceed() throws Exception {
        UUID id = UUID.randomUUID();
        String create = "/api/v1/posts/" + id + "/comments";
        String remove = "/api/v1/comments/" + id;
        Map<String, String> targets = new LinkedHashMap<>();
        targets.put("POST 후행 슬래시", "POST " + create + "/");
        targets.put("POST ;매트릭스(앞)", "POST /api;a=b/v1/posts/" + id + "/comments");
        targets.put("POST ;매트릭스(끝)", "POST " + create + ";x=1");
        targets.put("POST //api", "POST //api/v1/posts/" + id + "/comments");
        targets.put("POST 대문자 API", "POST /API/v1/posts/" + id + "/comments");
        targets.put("POST %2F", "POST /api/v1/posts/" + id + "%2Fcomments");
        targets.put("POST %2e%2e", "POST /api/v1/%2e%2e/v1/posts/" + id + "/comments");
        targets.put("POST 이중 슬래시(중간)", "POST /api/v1//posts/" + id + "/comments");
        targets.put("DELETE 후행 슬래시", "DELETE " + remove + "/");
        targets.put("DELETE ;매트릭스(앞)", "DELETE /api;a=b/v1/comments/" + id);
        targets.put("DELETE //api", "DELETE //api/v1/comments/" + id);
        targets.put("DELETE 대문자 API", "DELETE /API/v1/comments/" + id);
        targets.put("DELETE %2F", "DELETE /api/v1/comments%2F" + id);
        targets.put("DELETE 퍼센트 인코딩 api", "DELETE /%61pi/v1/comments/" + id);

        StringBuilder observed = new StringBuilder("\n경로 변형 관찰(상태 / 앱 도달):\n");
        for (var e : targets.entrySet()) {
            String[] parts = e.getValue().split(" ", 2);
            Response r = http.send(parts[0], parts[1], parts[0].equals("POST") ? JSON : Map.of(), parts[0].equals("POST") ? BODY : null);
            observed.append(String.format("  %-26s %-4d %s%n", e.getKey(), r.status(), r.reachedApp() ? "앱" : "컨테이너"));
            assertThat(r.status()).as(e.getKey()).isBetween(400, 499);
        }
        System.out.println(observed);
        assertThat(count("comments")).isZero();
        assertThat(count("idempotency_requests")).isZero();
    }
}
