package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.RawHttp.Response;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 스파이크 1 회귀: 세션이 생기기 전에 누군가 CSRF 토큰을 먼저 읽으면(앞으로 추가될 로깅·필터 등) 저장되지 않은 토큰이 요청에 남는다.
 * 로그인은 새 세션을 만든 뒤 토큰을 새로 발급해야 하며, 그러지 않으면 응답 토큰으로 한 쓰기가 403 이 된다.
 */
@Import(AuthLoginCsrfPreTouchHttpTest.PreTouch.class)
class AuthLoginCsrfPreTouchHttpTest extends AuthHttpSupport {

    @TestConfiguration
    static class PreTouch implements WebMvcConfigurer {
        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(new HandlerInterceptor() {
                @Override
                public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                    if (request.getAttribute(CsrfToken.class.getName()) instanceof CsrfToken token) {
                        token.getToken(); // 세션 생성 전 토큰을 먼저 읽는다
                    }
                    return true;
                }
            }).addPathPatterns(AuthPaths.LOGIN);
        }
    }

    @Test
    @DisplayName("로그인 전에 토큰이 먼저 읽혀도 응답 토큰은 새 세션에 저장된 것이라 그 토큰으로 쓰기 200")
    void tokenReissuedAfterSessionCreated() throws Exception {
        UUID actor = createAccount("pre@example.com", "pre@example.com", PASSWORD);
        Response login = login("pre@example.com", PASSWORD);
        assertThat(login.status()).isEqualTo(200);
        Response write = write(session(login));
        assertThat(write.status()).as(write.body()).isEqualTo(200);
        assertThat(write.body()).isEqualTo("actor=" + actor);
    }
}
