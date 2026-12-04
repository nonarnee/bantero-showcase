package com.bantero.auth;

import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DbFixtures;
import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기본 프로파일(local 아님) 보안 체인을 실제 HTTP 로 확인한다(ADR 0014 결정 1·4·5, 계약 §7 개정 R1~R3·R8, 백엔드 PR-1(a)).
 * 공개 읽기 3종만 익명 허용이고, 나머지는 익명 401, 경로 변형은 방화벽 400 이다. 익명 응답은 어떤 경우에도 세션 쿠키를 만들지 않는다.
 */
class SecurityChainHttpTest extends HttpSmokeTest {

    private static final Map<String, String> JSON = Map.of(
            "Content-Type", "application/json", "Idempotency-Key", "00000000-0000-4000-8000-0000000000aa");
    private static final String BODY = "{\"body\":\"익명 쓰기\"}";

    private UUID root;

    @BeforeEach
    void seed() {
        DbFixtures db = new DbFixtures(jdbc).baseline();
        root = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "원댓글", "ACTIVE", T0.plusSeconds(1), null, null);
    }

    private static void assertNoSession(Response r, String label) {
        assertThat(r.header("Set-Cookie")).as(label + " Set-Cookie").isNull();
    }

    /** API 오류 형식이고 본문 requestId 가 응답 헤더와 같다. */
    private static void assertApiError(Response r, int status, String code, String label) {
        assertThat(r.status()).as(label).isEqualTo(status);
        assertThat(r.reachedApp()).as(label + " 앱 도달").isTrue();
        assertThat(r.header("Content-Type")).as(label).startsWith("application/json");
        assertThat(r.body()).as(label)
                .contains("{\"error\":{\"code\":\"" + code + "\"")
                .contains("\"fieldErrors\":[]")
                .contains("\"requestId\":\"" + r.header("X-Request-Id") + "\"");
    }

    @Test
    @DisplayName("공개 읽기 3종: 익명 GET(쿼리 포함)·HEAD 는 200, 없는 게시글은 기존 404, canDelete=false, Set-Cookie 없음")
    void publicReadsAreOpen() throws Exception {
        Map<String, Integer> expected = new LinkedHashMap<>();
        expected.put("GET /api/v1/posts/" + POST_1, 200);
        expected.put("GET /api/v1/posts/" + POST_1 + "/threads", 200);
        expected.put("GET /api/v1/posts/" + POST_1 + "/threads?limit=1&authorKind=HUMAN", 200);
        expected.put("GET /api/v1/comments/" + root + "/replies", 200);
        expected.put("GET /api/v1/comments/" + root + "/replies?limit=5", 200);
        expected.put("HEAD /api/v1/posts/" + POST_1, 200);
        expected.put("HEAD /api/v1/posts/" + POST_1 + "/threads", 200);
        expected.put("HEAD /api/v1/comments/" + root + "/replies", 200);
        expected.put("GET /api/v1/posts/" + UUID.randomUUID(), 404); // 공개 자원이라 존재 여부는 기존대로 404
        expected.put("GET /api/v1/posts/" + POST_1.toString().toUpperCase(), 200); // UUID 대문자도 UUID 형식이다
        for (var e : expected.entrySet()) {
            String[] parts = e.getKey().split(" ", 2);
            Response r = http.send(parts[0], parts[1]);
            assertThat(r.status()).as(e.getKey()).isEqualTo(e.getValue());
            assertThat(r.reachedApp()).as(e.getKey()).isTrue();
            assertNoSession(r, e.getKey());
        }
        assertThat(http.send("GET", "/api/v1/posts/" + POST_1 + "/threads").body()).contains("\"canDelete\":false").doesNotContain("\"canDelete\":true");
    }

    @Test
    @DisplayName("공개 목록 밖은 익명 401 UNAUTHENTICATED(같은 본문 형식, WWW-Authenticate·Set-Cookie 없음): 쓰기·삭제·AI 작업 조회·미등록·OPTIONS·외부 /error·UUID 아닌 경로 변수·변형 경로")
    void everythingElseIs401() throws Exception {
        String job = UUID.randomUUID().toString();
        Map<String, String[]> targets = new LinkedHashMap<>();
        targets.put("POST 댓글 등록", new String[] {"POST", "/api/v1/posts/" + POST_1 + "/comments"});
        targets.put("DELETE 댓글", new String[] {"DELETE", "/api/v1/comments/" + root});
        targets.put("GET AI 작업 단건", new String[] {"GET", "/api/v1/ai-reply-jobs/" + job});
        targets.put("GET AI 작업 목록", new String[] {"GET", "/api/v1/posts/" + POST_1 + "/ai-reply-jobs?activeOnly=true"});
        targets.put("GET 미등록 경로", new String[] {"GET", "/api/v1/nothing"});
        targets.put("GET 루트", new String[] {"GET", "/"});
        targets.put("HEAD 미등록 경로", new String[] {"HEAD", "/api/v1/nothing"});
        targets.put("OPTIONS 공개 경로", new String[] {"OPTIONS", "/api/v1/posts/" + POST_1});
        targets.put("POST 공개 경로(405 대신)", new String[] {"POST", "/api/v1/posts/" + POST_1});
        targets.put("GET 외부 /error", new String[] {"GET", "/error"});
        targets.put("GET UUID 아닌 게시글", new String[] {"GET", "/api/v1/posts/not-a-uuid"});
        targets.put("GET UUID 아닌 스레드", new String[] {"GET", "/api/v1/posts/not-a-uuid/threads"});
        targets.put("GET UUID 아닌 답글", new String[] {"GET", "/api/v1/comments/not-a-uuid/replies"});
        targets.put("GET 비정규 UUID", new String[] {"GET", "/api/v1/posts/1-1-1-1-1"});
        targets.put("GET 후행 슬래시", new String[] {"GET", "/api/v1/posts/" + POST_1 + "/"});
        targets.put("GET 대문자 경로", new String[] {"GET", "/API/v1/posts/" + POST_1});
        targets.put("GET 공개 경로의 하위 경로", new String[] {"GET", "/api/v1/posts/" + POST_1 + "/threads/x"});
        for (var e : targets.entrySet()) {
            String method = e.getValue()[0];
            boolean write = method.equals("POST");
            Response r = http.send(method, e.getValue()[1], write ? JSON : Map.of(), write ? BODY : null);
            if (method.equals("HEAD")) {
                assertThat(r.status()).as(e.getKey()).isEqualTo(401); // HEAD 응답에는 본문이 없다
            } else {
                assertApiError(r, 401, "UNAUTHENTICATED", e.getKey());
                assertThat(r.body()).as(e.getKey()).contains("\"message\":\"로그인이 필요해요.\"");
            }
            assertThat(r.header("WWW-Authenticate")).as(e.getKey()).isNull();
            assertNoSession(r, e.getKey());
        }
        assertThat(count("comments")).isEqualTo(1);
        assertThat(count("idempotency_requests")).isZero();
    }

    @Test
    @DisplayName("경로 변형(;·//·%2e%2e·이중 슬래시)은 방화벽이 400 REQUEST_REJECTED(API 오류 형식)로 거절하고, 경로를 응답에 되돌리지 않는다")
    void firewallRejectionIs400() throws Exception {
        Map<String, String> targets = new LinkedHashMap<>();
        targets.put("GET ;매트릭스", "/api;a=b/v1/posts/" + POST_1);
        targets.put("GET ;끝", "/api/v1/posts/" + POST_1 + ";jsessionid=x");
        targets.put("GET //api", "//api/v1/posts/" + POST_1);
        targets.put("GET 이중 슬래시(중간)", "/api/v1//posts/" + POST_1);
        targets.put("GET %2e%2e", "/api/v1/posts/%2e%2e/posts/" + POST_1);
        for (var e : targets.entrySet()) {
            Response r = http.send("GET", e.getValue());
            assertApiError(r, 400, "REQUEST_REJECTED", e.getKey());
            assertThat(r.body()).as(e.getKey()).doesNotContain("jsessionid").doesNotContain("a=b").doesNotContain("%2e").doesNotContain("timestamp");
            assertNoSession(r, e.getKey());
        }
        // 쓰기도 같다(Content-Type·크기 검사는 체인보다 앞이라 정상 JSON 일 때 방화벽까지 온다).
        assertApiError(http.send("POST", "/api;a=b/v1/posts/" + POST_1 + "/comments", JSON, BODY), 400, "REQUEST_REJECTED", "POST ;");
        assertThat(count("comments")).isEqualTo(1);
    }

    @Test
    @DisplayName("판정 순서: 익명 쓰기는 415(Content-Type) → 413(크기) → 401 순이다(체인이 기존 필터 뒤)")
    void filterOrderIsPreserved() throws Exception {
        String path = "/api/v1/posts/" + POST_1 + "/comments";
        assertThat(http.send("POST", path, Map.of("Content-Type", "text/plain"), "x").status()).isEqualTo(415);
        assertThat(http.send("POST", path, JSON, " ".repeat(16 * 1024 + 1)).status()).isEqualTo(413);
        assertApiError(http.send("POST", path, JSON, BODY), 401, "UNAUTHENTICATED", "정상 JSON");
    }

    @Test
    @DisplayName("Spring Security 기본 보안 응답 헤더가 공개 읽기·401 응답에 붙는다(ADR 0014 영향의 외부 응답 변화)")
    void defaultSecurityHeaders() throws Exception {
        for (String target : new String[] {"/api/v1/posts/" + POST_1, "/api/v1/nothing"}) {
            Response r = http.send("GET", target);
            assertThat(r.header("X-Content-Type-Options")).as(target).isEqualTo("nosniff");
            assertThat(r.header("X-Frame-Options")).as(target).isEqualTo("DENY");
            assertThat(r.header("Cache-Control")).as(target).contains("no-store");
        }
    }

    @Test
    @DisplayName("방화벽은 경로 외 거절(비표준 메서드, 헤더 값의 제어문자)도 400 REQUEST_REJECTED 로 쓰고 500 이 되지 않는다")
    void firewallNonPathRejectionsAre400Not500() throws Exception {
        assertApiError(http.send("PROPFIND", "/api/v1/posts/" + POST_1, Map.of(), null), 400, "REQUEST_REJECTED", "PROPFIND 공개 경로");
        assertApiError(http.send("FOO", "/api/v1/nothing", Map.of(), null), 400, "REQUEST_REJECTED", "FOO 미등록");
        // C1 제어문자(U+0085, ISO-8859-1 바이트 0x85)가 든 헤더: 방화벽이 읽는 헤더면 400, 아무도 읽지 않는 헤더면 그대로 처리된다. 어느 쪽도 500 이 아니다.
        assertApiError(http.send("GET", "/api/v1/posts/" + POST_1, Map.of("Accept", "a\u0085b"), null), 400, "REQUEST_REJECTED", "Accept 제어문자");
        for (String h : new String[] {"Origin", "X-Anything"}) {
            Response r = http.send("GET", "/api/v1/posts/" + POST_1, Map.of(h, "a\u0085b"), null);
            assertThat(r.status()).as(h).isIn(200, 400);
            assertNoSession(r, h);
        }
    }
}
