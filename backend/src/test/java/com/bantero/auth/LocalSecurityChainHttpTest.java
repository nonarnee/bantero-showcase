package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;

/**
 * local 프로파일의 보안 체인은 개발 흐름을 보존한다(모두 허용, CSRF 끔): 기존 404·405·400 응답이 그대로다(계약 R8 의 "404·405 형식 검증은
 * local 등 체인 밖 경로로 보존"). 경로 방화벽만은 FilterChainProxy 전역이라 local 에도 적용된다.
 */
@ActiveProfiles("local")
class LocalSecurityChainHttpTest extends HttpSmokeTest {

    private static void assertApiError(Response r, int status, String code, String label) {
        assertThat(r.status()).as(label).isEqualTo(status);
        assertThat(r.body()).as(label)
                .contains("{\"error\":{\"code\":\"" + code + "\"")
                .contains("\"requestId\":\"" + r.header("X-Request-Id") + "\"");
        assertThat(r.header("Set-Cookie")).as(label + " Set-Cookie").isNull();
    }

    @Test
    @DisplayName("local: 미등록 경로 404 NOT_FOUND, 메서드 불일치 405, 형식 오류 400, 작업 조회는 개발 사용자로 동작(401 아님)")
    void localKeepsExistingResponses() throws Exception {
        assertApiError(http.send("GET", "/api/v1/nothing"), 404, "NOT_FOUND", "미등록");
        assertApiError(http.send("POST", "/api/v1/posts/" + UUID.randomUUID(), Map.of("Content-Type", "application/json"), "{}"),
                405, "METHOD_NOT_ALLOWED", "405");
        assertApiError(http.send("GET", "/api/v1/posts/not-a-uuid"), 400, "VALIDATION_ERROR", "형식 오류");
        assertApiError(http.send("GET", "/api/v1/ai-reply-jobs/" + UUID.randomUUID()), 404, "JOB_NOT_FOUND", "작업 단건");
        assertThat(http.send("GET", "/api/v1/posts/" + UUID.randomUUID()).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("local 에도 방화벽은 적용된다: `;` 경로는 400 REQUEST_REJECTED")
    void firewallAppliesToLocal() throws Exception {
        assertApiError(http.send("GET", "/api;a=b/v1/posts/" + UUID.randomUUID()), 400, "REQUEST_REJECTED", ";");
    }
}
