package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 세션 쿠키·추적 방식·프록시 전달 헤더 기본값(application.properties, PR-1(b-1))이 실제 Tomcat 에 적용되는지 실제 HTTP 로 확인한다
 * (Boot 4.1 속성 이름이 맞는지). Boot 의 internal-proxies 기본값도 127.x 를 신뢰하므로, 우리 값(127.0.0.1/32)이 실제로 적용됨은
 * 음성 대조 {@link UntrustedProxyHttpTest}(다른 CIDR 이면 전달 헤더 무시)와 함께 읽는다.
 * 운영에는 아직 세션을 만드는 경로가 없어(로그인은 PR-1(b-2)) 시험 전용 컨트롤러가 세션을 만든다. 이 설정은 프로파일과 무관한 서버 설정이라
 * 보안 체인이 모두 허용인 local 프로파일로 띄운다(application-local.properties 는 이 속성들을 덮어쓰지 않는다 — 아래 단언으로 함께 확인).
 */
@ActiveProfiles("local")
@Import(SessionCookieHttpTest.SessionProbe.class)
class SessionCookieHttpTest extends HttpSmokeTest {

    @RestController
    static class SessionProbe {
        @GetMapping("/api/v1/_test/session-probe")
        String probe(HttpServletRequest request, HttpServletResponse response) {
            request.getSession(true);
            return "remote=" + request.getRemoteAddr() + ";secure=" + request.isSecure() + ";encoded=" + response.encodeURL("/x");
        }

        @GetMapping("/api/v1/_test/no-session-probe")
        String noSession(HttpServletRequest request) {
            return "remote=" + request.getRemoteAddr() + ";secure=" + request.isSecure();
        }
    }

    private static List<String> setCookieLines(Response r) {
        return Arrays.stream(r.raw().split("\r\n"))
                .takeWhile(line -> !line.isEmpty())
                .filter(line -> line.regionMatches(true, 0, "Set-Cookie:", 0, "Set-Cookie:".length()))
                .toList();
    }

    @Test
    @DisplayName("세션 쿠키: __Host-bantero_sid, Path=/, Secure, HttpOnly, SameSite=Lax, Domain·Max-Age·Expires 없음, URL 에 세션 ID 를 붙이지 않음")
    void sessionCookieAttributes() throws Exception {
        Response r = http.send("GET", "/api/v1/_test/session-probe");
        assertThat(r.status()).isEqualTo(200);

        List<String> cookies = setCookieLines(r);
        assertThat(cookies).hasSize(1);
        String cookie = cookies.get(0);
        assertThat(cookie).startsWith("Set-Cookie: __Host-bantero_sid=");
        List<String> attributes = Arrays.stream(cookie.substring(cookie.indexOf(';') + 1).split(";")).map(String::trim).toList();
        assertThat(attributes).contains("Path=/", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(attributes).noneMatch(a -> a.regionMatches(true, 0, "Domain", 0, 6))
                .noneMatch(a -> a.regionMatches(true, 0, "Max-Age", 0, 7))
                .noneMatch(a -> a.regionMatches(true, 0, "Expires", 0, 7));
        assertThat(cookie).doesNotContain("JSESSIONID");
        // tracking-modes=cookie: 서블릿이 URL 에 세션 ID(;jsessionid=)를 붙이지 않는다.
        assertThat(r.body()).contains("encoded=/x").doesNotContainIgnoringCase("jsessionid");
    }

    @Test
    @DisplayName("세션을 만들지 않는 요청은 Set-Cookie 가 없다(양성 대조: 위 시험의 쿠키는 세션 생성 때문)")
    void noSessionNoCookie() throws Exception {
        Response r = http.send("GET", "/api/v1/_test/no-session-probe");
        assertThat(r.status()).isEqualTo(200);
        assertThat(setCookieLines(r)).isEmpty();
    }

    @Test
    @DisplayName("프록시 전달 헤더: 127.0.0.1 에서 온 X-Forwarded-For·X-Forwarded-Proto 를 신뢰해 클라이언트 IP·https 를 반영한다(native + CIDR 127.0.0.1/32)")
    void forwardedHeadersFromLoopbackProxyAreTrusted() throws Exception {
        Response plain = http.send("GET", "/api/v1/_test/no-session-probe");
        assertThat(plain.body()).contains("remote=127.0.0.1;").contains("secure=false");
        assertThat(plain.header("Strict-Transport-Security")).isNull();

        Response forwarded = http.send("GET", "/api/v1/_test/no-session-probe",
                Map.of("X-Forwarded-For", "203.0.113.9", "X-Forwarded-Proto", "https"), null);
        assertThat(forwarded.status()).isEqualTo(200);
        assertThat(forwarded.body()).contains("remote=203.0.113.9;").contains("secure=true");
        // 외부 응답 변화(계약 §7 "PR-1(b-1) 구현 상태"): 프록시가 https 로 전달한 요청은 secure 가 되어 Spring Security 기본 HSTS 가 붙는다.
        assertThat(forwarded.header("Strict-Transport-Security")).isEqualTo("max-age=31536000 ; includeSubDomains");
    }

    @Test
    @DisplayName("X-Forwarded-For 체인: 신뢰 프록시(127.0.0.1) 바로 앞의 주소만 클라이언트로 본다(왼쪽의 위조 가능한 값을 쓰지 않음)")
    void forwardedChainUsesRightmostUntrusted() throws Exception {
        Response r = http.send("GET", "/api/v1/_test/no-session-probe", Map.of("X-Forwarded-For", "198.51.100.7, 203.0.113.9"), null);
        assertThat(r.body()).contains("remote=203.0.113.9;");
    }
}
