package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bantero.support.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** CORS: local 에서만 Vite 개발 origin 을 허용하고, 기본 프로파일은 CORS 헤더가 전혀 붙지 않는다. */
@AutoConfigureMockMvc
class CorsApiTest extends DatabaseTest {

    private static final String VITE = "http://localhost:5173";
    private static final String VITE_IP = "http://127.0.0.1:5173";

    @Autowired MockMvc mvc;

    private static String commentPath() {
        return "/api/v1/posts/" + UUID.randomUUID() + "/comments";
    }

    @Nested
    @ActiveProfiles("local")
    @AutoConfigureMockMvc
    class Local {

        @Test
        @DisplayName("허용 origin(두 가지)의 preflight: 200 + 허용 origin·메서드·헤더, 자격증명 없음, maxAge 600")
        void preflightAllowed() throws Exception {
            for (String origin : new String[] {VITE, VITE_IP}) {
                MvcResult result = mvc.perform(options("/api/v1/comments/" + UUID.randomUUID())
                                .header("Origin", origin)
                                .header("Access-Control-Request-Method", "DELETE")
                                .header("Access-Control-Request-Headers", "content-type,idempotency-key"))
                        .andExpect(status().isOk())
                        .andExpect(header().string("Access-Control-Allow-Origin", origin))
                        .andExpect(header().string("Access-Control-Max-Age", "600"))
                        .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"))
                        .andReturn();
                assertThat(result.getResponse().getHeader("Access-Control-Allow-Methods")).contains("DELETE", "POST", "GET");
                assertThat(result.getResponse().getHeader("Access-Control-Allow-Headers").toLowerCase())
                        .contains("content-type", "idempotency-key");
            }
        }

        @Test
        @DisplayName("허용하지 않는 origin·메서드·헤더의 preflight 는 403")
        void preflightRejected() throws Exception {
            mvc.perform(options("/api/v1/comments/" + UUID.randomUUID())
                            .header("Origin", "http://localhost:3000").header("Access-Control-Request-Method", "DELETE"))
                    .andExpect(status().isForbidden()).andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
            mvc.perform(options("/api/v1/comments/" + UUID.randomUUID())
                            .header("Origin", VITE).header("Access-Control-Request-Method", "PUT"))
                    .andExpect(status().isForbidden());
            mvc.perform(options(commentPath())
                            .header("Origin", VITE).header("Access-Control-Request-Method", "POST")
                            .header("Access-Control-Request-Headers", "authorization"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("실제 요청: 응답에 허용 origin·Expose-Headers(X-Request-Id)·Vary: Origin 이 붙는다(404 도 마찬가지)")
        void actualRequestHeaders() throws Exception {
            MvcResult result = mvc.perform(get("/api/v1/posts/" + UUID.randomUUID()).header("Origin", VITE))
                    .andExpect(status().isNotFound())
                    .andExpect(header().string("Access-Control-Allow-Origin", VITE))
                    .andExpect(header().string("Access-Control-Expose-Headers", RequestIdFilter.HEADER))
                    .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"))
                    .andReturn();
            assertThat(result.getResponse().getHeaders("Vary")).anyMatch(v -> v.contains("Origin"));
        }

        @Test
        @DisplayName("오류 응답(400·401)에도 허용 origin 헤더가 유지된다")
        void errorResponsesKeepHeaders() throws Exception {
            // 개발 사용자 actor 가 DB 에 없으면 등록은 401 이다(시드 전).
            mvc.perform(post(commentPath()).header("Origin", VITE).header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("Access-Control-Allow-Origin", VITE));
            mvc.perform(post(commentPath()).header("Origin", VITE).header("Idempotency-Key", "nope")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Access-Control-Allow-Origin", VITE));
        }

        @Test
        @DisplayName("허용하지 않는 origin 의 실제 쓰기는 403 이고 DB 가 바뀌지 않는다(인증보다 먼저 거절)")
        void disallowedOriginWriteIsRejected() throws Exception {
            mvc.perform(post(commentPath()).header("Origin", "http://evil.example")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
            assertThat(jdbc.sql("select count(*) from comments").query(Long.class).single()).isZero();
            assertThat(jdbc.sql("select count(*) from idempotency_requests").query(Long.class).single()).isZero();
        }

        @Test
        @DisplayName("Origin 헤더가 없는 요청에는 CORS 헤더가 붙지 않는다")
        void noOriginNoHeaders() throws Exception {
            mvc.perform(get("/api/v1/posts/" + UUID.randomUUID()))
                    .andExpect(status().isNotFound())
                    .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        }
    }

    @Test
    @DisplayName("기본 프로파일: 허용 origin 이 없어 preflight·실제 요청 어디에도 CORS 헤더가 붙지 않는다")
    void defaultProfileHasNoCorsHeaders() throws Exception {
        MvcResult preflight = mvc.perform(options("/api/v1/comments/" + UUID.randomUUID())
                        .header("Origin", VITE).header("Access-Control-Request-Method", "DELETE"))
                .andReturn();
        assertThat(preflight.getResponse().getHeaderNames()).noneMatch(n -> n.startsWith("Access-Control-"));
        MvcResult actual = mvc.perform(get("/api/v1/posts/" + UUID.randomUUID()).header("Origin", VITE)).andReturn();
        assertThat(actual.getResponse().getHeaderNames()).noneMatch(n -> n.startsWith("Access-Control-"));
        // 실제 쓰기는 익명이라 CORS 와 무관하게 401 이다.
        mvc.perform(post(commentPath()).header("Origin", VITE).header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"))
                .andExpect(status().isUnauthorized());
    }
}
