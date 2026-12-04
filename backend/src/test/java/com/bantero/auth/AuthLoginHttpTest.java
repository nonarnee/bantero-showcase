package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.RawHttp.Response;
import com.bantero.support.TestPublicUrl;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 로그인·로그아웃·/auth/me 실제 HTTP(계약 §7 개정 R1·R3·R4·R5·R7, PR-1(b-2)). */
class AuthLoginHttpTest extends AuthHttpSupport {

    @Test
    @DisplayName("로그인 성공: 200 {authenticated:true, csrfToken}, 세션 쿠키 하나(__Host-·Secure·HttpOnly·SameSite=Lax·Path=/), 그 토큰으로 쓰기가 그 계정의 actor 로 된다")
    void loginThenWriteAsAccountActor() throws Exception {
        UUID actor = createAccount("Ann.Lee+beta@Example.com", "ann.lee@example.com", PASSWORD);
        Response login = login("  Ann.Lee+beta@Example.com ", PASSWORD);
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.body()).contains("\"authenticated\":true").contains("\"csrfToken\":\"");
        List<String> cookies = setCookieLines(login);
        assertThat(cookies).hasSize(1);
        List<String> attributes = Arrays.stream(cookies.get(0).split(";")).map(String::trim).toList();
        assertThat(cookies.get(0)).startsWith("Set-Cookie: __Host-bantero_sid=");
        assertThat(attributes).contains("Path=/", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(login.body()).doesNotContain("ann.lee").doesNotContain(PASSWORD).doesNotContain(actor.toString());

        Session s = session(login);
        Response write = write(s);
        assertThat(write.status()).as(write.body()).isEqualTo(200);
        assertThat(write.body()).isEqualTo("actor=" + actor);
        assertThat(setCookieLines(write)).isEmpty();
    }

    @Test
    @DisplayName("CSRF: 로그인 세션의 쓰기에 토큰이 없거나 틀리면 403 CSRF_REJECTED, 익명은 401. 응답 토큰이 아닌 값(마스킹 전 원본 형식 등)은 거절")
    void csrfRequiredAfterLogin() throws Exception {
        createAccount("csrf@example.com");
        Session s = loginOk("csrf@example.com");
        assertThat(code(send("POST", PROBE, s.sid(), null))).isEqualTo("CSRF_REJECTED");
        assertThat(code(send("POST", PROBE, s.sid(), UUID.randomUUID().toString()))).isEqualTo("CSRF_REJECTED");
        assertThat(send("POST", PROBE, null, s.token()).status()).isEqualTo(401);
        assertThat(write(s).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("/auth/me: 익명 200 {authenticated:false} 이고 Set-Cookie 없음. 로그인 뒤 true + 호출마다 다른 마스킹 토큰이고 그 토큰으로 쓰기 200")
    void meDeliversCsrfToken() throws Exception {
        Response anon = http.send("GET", AuthPaths.ME);
        assertThat(anon.status()).isEqualTo(200);
        assertThat(anon.body()).contains("\"authenticated\":false");
        assertThat(setCookieLines(anon)).isEmpty();
        assertThat(http.send("HEAD", AuthPaths.ME).status()).isEqualTo(200);

        createAccount("me@example.com");
        Session s = loginOk("me@example.com");
        Response me1 = send("GET", AuthPaths.ME, s.sid(), null);
        Response me2 = send("GET", AuthPaths.ME, s.sid(), null);
        assertThat(me1.body()).contains("\"authenticated\":true");
        assertThat(token(me1)).isNotNull().isNotEqualTo(token(me2));
        assertThat(write(new Session(s.sid(), token(me1))).status()).isEqualTo(200);
        assertThat(write(new Session(s.sid(), token(me2))).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("실패는 모두 같은 401 LOGIN_FAILED(없는 계정·틀린 비밀번호·형식 오류 이메일·빈 본문·null 필드)이고 세션을 만들지 않는다")
    void failuresAreIndistinguishable() throws Exception {
        createAccount("known@example.com");
        List<Response> failures = List.of(
                login("known@example.com", "wrong password!"),
                login("unknown@example.com", PASSWORD),
                login("비아스키@example.com", PASSWORD),
                login("\"quoted\"@example.com", PASSWORD),
                login(null, PASSWORD),
                login("known@example.com", null),
                http.send("POST", AuthPaths.LOGIN, sameOrigin(), "{}"));
        String expected = bodyWithoutRequestId(failures.get(0));
        for (Response r : failures) {
            assertThat(r.status()).isEqualTo(401);
            assertThat(code(r)).isEqualTo("LOGIN_FAILED");
            assertThat(bodyWithoutRequestId(r)).isEqualTo(expected);
            assertThat(setCookieLines(r)).isEmpty();
            assertThat(r.header("WWW-Authenticate")).isNull();
        }
        // 본문 없이 보내도(Content-Type 없음) 같은 401
        Map<String, String> originOnly = Map.of("Origin", TestPublicUrl.VALUE);
        assertThat(code(http.send("POST", AuthPaths.LOGIN, originOnly, null))).isEqualTo("LOGIN_FAILED");
        // 깨진 JSON 은 기존 계약대로 400
        assertThat(http.send("POST", AuthPaths.LOGIN, sameOrigin(), "{깨진").status()).isEqualTo(400);
    }

    @Test
    @DisplayName("72바이트: 정확히 72바이트 비밀번호는 로그인되고, 앞 72바이트가 같은 73바이트는 401(bcrypt 가 잘라 비교해도 통과시키지 않음)")
    void passwordOver72BytesFails() throws Exception {
        String p72 = "가".repeat(24); // UTF-8 3바이트 × 24 = 72
        createAccount("long@example.com", "long@example.com", p72);
        assertThat(code(login("long@example.com", p72 + "x"))).isEqualTo("LOGIN_FAILED");
        assertThat(login("long@example.com", p72).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("재로그인(A→B): 새 세션 ID, 옛 세션은 401, 옛 토큰은 새 세션에서 403, 쓰기 actor 는 B")
    void reloginRotatesSessionAndToken() throws Exception {
        createAccount("a@example.com");
        UUID b = createAccount("b@example.com");
        Session a = loginOk("a@example.com");
        Map<String, String> h = sameOrigin();
        h.put("Cookie", "__Host-bantero_sid=" + a.sid());
        Session sb = session(http.send("POST", AuthPaths.LOGIN, h, json("b@example.com", PASSWORD)));
        assertThat(sb.sid()).isNotEqualTo(a.sid());
        assertThat(sb.token()).isNotEqualTo(a.token());
        assertThat(write(a).status()).isEqualTo(401);
        assertThat(code(write(new Session(sb.sid(), a.token())))).isEqualTo("CSRF_REJECTED");
        assertThat(write(sb).body()).isEqualTo("actor=" + b);
    }

    @Test
    @DisplayName("로그아웃: 204 + 만료 쿠키(Secure·HttpOnly·SameSite=Lax·Path=/·Max-Age=0), 그 뒤 같은 쿠키는 익명. 토큰 없음·교차 출처·출처 정보 없음은 403, 익명이면 401")
    void logout() throws Exception {
        createAccount("out@example.com");
        Session s = loginOk("out@example.com");
        assertThat(code(send("POST", AuthPaths.LOGOUT, s.sid(), null))).isEqualTo("CSRF_REJECTED");
        assertThat(send("POST", AuthPaths.LOGOUT, null, null).status()).isEqualTo(401);

        // 같은 출처 검사(R4)는 로그아웃에도 적용된다: 유효 세션·토큰이어도 교차 출처·출처 정보 없음은 403 CSRF_REJECTED 이고 세션은 남는다.
        Map<String, String> cross = new LinkedHashMap<>(Map.of("Cookie", "__Host-bantero_sid=" + s.sid(), "X-CSRF-TOKEN", s.token()));
        assertThat(code(http.send("POST", AuthPaths.LOGOUT, cross, null))).isEqualTo("CSRF_REJECTED");
        assertThat(code(http.send("POST", AuthPaths.LOGOUT, with(cross, "Origin", "https://evil.test"), null))).isEqualTo("CSRF_REJECTED");
        assertThat(write(s).status()).isEqualTo(200);

        Response out = send("POST", AuthPaths.LOGOUT, s.sid(), s.token());
        assertThat(out.status()).isEqualTo(204);
        List<String> cookies = setCookieLines(out);
        assertThat(cookies).hasSize(1);
        assertThat(cookies.get(0)).startsWith("Set-Cookie: __Host-bantero_sid=;").contains("Max-Age=0").contains("Path=/").contains("Secure").contains("HttpOnly").contains("SameSite=Lax");
        assertThat(write(s).status()).isEqualTo(401);
        assertThat(send("GET", AuthPaths.ME, s.sid(), null).body()).contains("\"authenticated\":false");
    }

    @Test
    @DisplayName("같은 출처(R4): Origin 이 공개 URL 과 같거나, Origin 없이 Sec-Fetch-Site: same-origin 이면 통과. 다른 Origin·둘 다 없음·Origin 2개·제어문자는 403 CSRF_REJECTED(500 아님)")
    void sameOriginRequiredForLogin() throws Exception {
        createAccount("origin@example.com");
        String body = json("origin@example.com", PASSWORD);
        Map<String, String> json = Map.of("Content-Type", "application/json");

        assertThat(code(http.send("POST", AuthPaths.LOGIN, json, body))).isEqualTo("CSRF_REJECTED");
        assertThat(code(http.send("POST", AuthPaths.LOGIN, with(json, "Origin", "https://evil.test"), body))).isEqualTo("CSRF_REJECTED");
        assertThat(code(http.send("POST", AuthPaths.LOGIN, with(json, "Origin", "null"), body))).isEqualTo("CSRF_REJECTED");
        assertThat(code(http.send("POST", AuthPaths.LOGIN, with(json, "Origin", TestPublicUrl.VALUE + ":443"), body))).isEqualTo("CSRF_REJECTED");
        assertThat(code(http.send("POST", AuthPaths.LOGIN, with(json, "Sec-Fetch-Site", "cross-site"), body))).isEqualTo("CSRF_REJECTED");
        // 값 끝의 탭은 HTTP 의 선택 공백이라 Tomcat 이 지운다. 값 가운데의 제어문자는 방화벽이 거절하며 500 이 아니어야 한다.
        Map<String, String> tab = with(json, "Origin", "https://bantero\t.test");
        Response tabbed = http.send("POST", AuthPaths.LOGIN, tab, body);
        assertThat(tabbed.status()).isIn(400, 403);
        Response twoOrigins = http.send("POST", AuthPaths.LOGIN, with(with(json, "Origin", TestPublicUrl.VALUE), "origin", TestPublicUrl.VALUE), body);
        assertThat(twoOrigins.status()).isEqualTo(403);

        assertThat(http.send("POST", AuthPaths.LOGIN, with(json, "Sec-Fetch-Site", "same-origin"), body).status()).isEqualTo(200);
        assertThat(http.send("POST", AuthPaths.LOGIN, with(json, "Origin", TestPublicUrl.VALUE), body).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("같은 출처 검사로 거절된 요청은 실패로 계수되지 않는다: 교차 출처로 틀린 비밀번호 20회 뒤에도 정상 로그인은 바로 200")
    void rejectedOriginDoesNotCount() throws Exception {
        createAccount("count@example.com");
        Map<String, String> cross = with(Map.of("Content-Type", "application/json"), "Origin", "https://evil.test");
        for (int i = 0; i < 20; i++) {
            assertThat(http.send("POST", AuthPaths.LOGIN, cross, json("count@example.com", "wrong")).status()).isEqualTo(403);
        }
        assertThat(login("count@example.com", PASSWORD).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("피해자 DoS 회귀: IP X 에서 이메일 E 로 25회 실패해도 IP Y 의 E 로그인은 즉시 200")
    void victimDosRegression() throws Exception {
        createAccount("dos@example.com");
        for (int i = 0; i < 25; i++) {
            loginFrom("203.0.113.66", "dos@example.com", "wrong");
        }
        assertThat(loginFrom("192.0.2.77", "dos@example.com", PASSWORD).status()).isEqualTo(200);
    }

    private static Map<String, String> with(Map<String, String> base, String k, String v) {
        Map<String, String> m = new LinkedHashMap<>(base);
        m.put(k, v);
        return m;
    }
}
