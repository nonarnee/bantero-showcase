package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 쓰기 API 는 사용자가 없으면 401 이다(계약 §7). 실제 쓰기 매핑이 아직 없어서 시험용 쓰기 컨트롤러를 둔다.
 * 전수 검사는 컨텍스트에 등록된 모든 비-GET 매핑을 순회하므로, 나중에 추가되는 쓰기 API 도 자동으로 대상이 된다.
 * PR-1(a) 부터 기본 프로파일의 익명 쓰기 401 은 보안 체인(CSRF 검사의 위임형 접근 거부 처리기 → 익명이면 401)이 내고 본문은 같다(계약 R8).
 * {@link WriteAuthInterceptor} 는 체인 뒤의 2차 방어선이다: 체인을 통과했지만 actor 가 없는 요청을 막는다.
 */
@AutoConfigureMockMvc
@Import(WriteAuthApiTest.WriteProbe.class)
class WriteAuthApiTest extends DatabaseTest {

    @RestController
    static class WriteProbe {
        record Body(String body) {}

        @PostMapping("/api/v1/_test/posts/{id}/write")
        String write(@PathVariable UUID id, @RequestBody Body body) {
            return "ok";
        }

        @DeleteMapping("/api/v1/_test/items/{id}")
        String remove(@PathVariable UUID id) {
            return "ok";
        }
    }

    @Autowired MockMvc mvc;
    @Autowired RequestMappingHandlerMapping mapping;

    @Test
    @DisplayName("익명(local 아님): 등록된 모든 쓰기 매핑이 401 UNAUTHENTICATED 이고 본문은 읽지도 않는다")
    void everyWriteMappingIs401ForAnonymous() throws Exception {
        List<String> checked = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (var entry : mapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = entry.getKey();
            HandlerMethod method = entry.getValue();
            if (!method.getBeanType().getName().startsWith("com.bantero.")) {
                continue; // Spring Boot 의 /error 등
            }
            Set<HttpMethod> methods = info.getMethodsCondition().getMethods().stream()
                    .map(m -> HttpMethod.valueOf(m.name())).collect(java.util.stream.Collectors.toSet());
            for (HttpMethod m : methods) {
                if (m == HttpMethod.GET || m == HttpMethod.HEAD || m == HttpMethod.OPTIONS) {
                    continue;
                }
                for (String pattern : info.getPatternValues()) {
                    if (pattern.equals(AuthPaths.LOGIN)) {
                        // 계약 R1·R4: 로그인은 익명 허용 쓰기다(CSRF 대신 같은 출처 검사). 같은 상수가 WriteAuthInterceptor 제외 목록이다. AuthLoginHttpTest 가 따로 검증한다.
                        assertThat(AuthPaths.WRITE_AUTH_EXCLUDED).contains(pattern);
                        skipped.add(m + " " + pattern);
                        continue;
                    }
                    String path = pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                    // 깨진 JSON 을 보내도 400 이 아니라 401 이어야 한다: 인증이 본문 파싱보다 먼저다.
                    mvc.perform(request(m, path).contentType(MediaType.APPLICATION_JSON).content("{깨진"))
                            .andExpect(status().isUnauthorized())
                            .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"))
                            .andExpect(jsonPath("$.error.message").value("로그인이 필요해요."))
                            .andExpect(jsonPath("$.error.requestId").isString())
                            .andExpect(header().doesNotExist("Set-Cookie"))
                            .andExpect(header().doesNotExist("WWW-Authenticate"));
                    checked.add(m + " " + pattern);
                }
            }
        }
        assertThat(checked).contains("POST /api/v1/_test/posts/{id}/write", "DELETE /api/v1/_test/items/{id}", "POST " + AuthPaths.LOGOUT);
        assertThat(skipped).containsExactly("POST " + AuthPaths.LOGIN);
    }

    @Test
    @DisplayName("익명이어도 읽기(GET)는 그대로 동작한다")
    void readsStayOpen() throws Exception {
        mvc.perform(get("/api/v1/posts/" + UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("익명이 없는 경로로 쓰기를 보내도 401 이다(PR-1(a) 부터 보안 체인이 먼저 막는다). Content-Type 불일치는 체인 이전의 415 다")
    void unknownWritePathIs401ForAnonymous() throws Exception {
        mvc.perform(delete("/api/v1/nothing")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
    }

    @Test
    @DisplayName("2차 방어선: 체인을 통과(인증·CSRF 토큰)했어도 actor 가 없으면 인터셉터가 본문 파싱 전에 401 UNAUTHENTICATED 로 막는다")
    void interceptorStillBlocksAuthenticatedWithoutActor() throws Exception {
        mvc.perform(post("/api/v1/_test/posts/" + UUID.randomUUID() + "/write").with(user("security-test-user")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{깨진"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        // 없는 경로는 정적 리소스 핸들러에도 인터셉터가 걸려 401 이다(기존 동작 보존).
        mvc.perform(delete("/api/v1/nothing").with(user("security-test-user")).with(csrf())).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("인증 사용자의 CSRF 토큰 없음·틀림은 403 CSRF_REJECTED 이고, 익명의 CSRF 실패는 401 이다(계약 R3)")
    void csrfRejectionIs403ForAuthenticated() throws Exception {
        String path = "/api/v1/_test/posts/" + UUID.randomUUID() + "/write";
        mvc.perform(post(path).with(user("security-test-user")).contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("CSRF_REJECTED"))
                .andExpect(jsonPath("$.error.requestId").isString());
        mvc.perform(post(path).with(user("security-test-user")).with(csrf().useInvalidToken())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("CSRF_REJECTED"));
        mvc.perform(post(path).with(csrf().useInvalidToken()).contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
    }

    @Nested
    @ActiveProfiles("local")
    @AutoConfigureMockMvc
    class LocalDevUser {
        @Test
        @DisplayName("local(개발 사용자 있음): 쓰기가 인터셉터를 통과한다")
        void writeAllowedWithDevUser() throws Exception {
            mvc.perform(post("/api/v1/_test/posts/" + UUID.randomUUID() + "/write")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                    .andExpect(status().isOk());
        }
    }
}
