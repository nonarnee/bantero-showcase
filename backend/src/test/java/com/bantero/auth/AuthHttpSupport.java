package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HttpSmokeTest;
import com.bantero.support.RawHttp.Response;
import com.bantero.support.TestPublicUrl;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 계정 로그인 실제 HTTP 시험의 기반(기본 프로파일 = local 이 아님, 실제 Tomcat). 세션 쿠키는 {@code Secure} 라 시험이 {@code Cookie} 헤더로 직접 보낸다.
 * 시험 전용 컨트롤러: 쓰기 {@code POST /api/v1/_test/auth-probe}(현재 actor 를 돌려줌, 인증·CSRF·WriteAuthInterceptor 를 지남),
 * 인증 필요 읽기 {@code GET /api/v1/_test/auth-probe}.
 */
@Import(AuthHttpSupport.AuthProbe.class)
abstract class AuthHttpSupport extends HttpSmokeTest {

    static final String PROBE = "/api/v1/_test/auth-probe";
    static final String PASSWORD = "correct horse battery";
    /** DB 의 timestamptz 는 마이크로초. 세션 스냅샷 비교가 마이크로초 값으로 맞는지 보려고 0 이 아닌 마이크로초를 쓴다. */
    static final Instant CHANGED_AT = Instant.parse("2026-11-30T00:00:00.123456Z");

    private static final PasswordEncoder ENCODER = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    private static final Map<String, String> HASHES = new ConcurrentHashMap<>();
    private static final Pattern SID = Pattern.compile("__Host-bantero_sid=([^;,]*)");
    private static final Pattern TOKEN = Pattern.compile("\"csrfToken\":\"([^\"]+)\"");

    @RestController
    static class AuthProbe {
        private final CurrentUserProvider users;

        AuthProbe(CurrentUserProvider users) {
            this.users = users;
        }

        @PostMapping(PROBE)
        String write() {
            return "actor=" + users.currentActorId().map(UUID::toString).orElse("none");
        }

        @GetMapping(PROBE)
        String read() {
            return "actor=" + users.currentActorId().map(UUID::toString).orElse("none");
        }
    }

    @org.springframework.beans.factory.annotation.Autowired LoginAttemptLimiter limiter;

    @org.junit.jupiter.api.BeforeEach
    void clearLoginCounters() {
        limiter.clear();
    }

    static String hash(String password) {
        return HASHES.computeIfAbsent(password, ENCODER::encode);
    }

    /** HUMAN actor 와 그 계정을 만든다. 돌려주는 값은 actor id. */
    UUID createAccount(String email, String canonical, String password) {
        UUID actor = UUID.randomUUID();
        jdbc.sql("insert into actors(id, kind, display_name) values (:id, 'HUMAN', '사람')").param("id", actor).update();
        jdbc.sql("""
                insert into accounts(id, actor_id, email, email_canonical, password_hash, terms_version, terms_accepted_at, created_at, password_changed_at)
                values (:id, :actor, :email, :canonical, :hash, 'beta-2026-12', :at, :at, :changed)
                """)
                .param("id", UUID.randomUUID()).param("actor", actor).param("email", email).param("canonical", canonical)
                .param("hash", hash(password)).param("at", java.sql.Timestamp.from(CHANGED_AT))
                .param("changed", java.sql.Timestamp.from(CHANGED_AT)).update();
        return actor;
    }

    UUID createAccount(String email) {
        return createAccount(email, email.toLowerCase(java.util.Locale.ROOT), PASSWORD);
    }

    static String json(String email, String password) {
        return "{\"email\":" + quote(email) + ",\"password\":" + quote(password) + "}";
    }

    private static String quote(String v) {
        return v == null ? "null" : "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static Map<String, String> sameOrigin() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Origin", TestPublicUrl.VALUE);
        h.put("Content-Type", "application/json");
        return h;
    }

    Response login(String email, String password) throws IOException {
        return http.send("POST", AuthPaths.LOGIN, sameOrigin(), json(email, password));
    }

    Response loginFrom(String clientIp, String email, String password) throws IOException {
        Map<String, String> h = sameOrigin();
        h.put("X-Forwarded-For", clientIp); // 127.0.0.1 에서 온 전달 헤더는 신뢰된다(PR-1(b-1))
        return http.send("POST", AuthPaths.LOGIN, h, json(email, password));
    }

    /** 로그인 성공 응답에서 세션 ID 와 CSRF 토큰을 꺼낸다. */
    record Session(String sid, String token) {}

    static Session session(Response login) {
        assertThat(login.status()).as(login.body()).isEqualTo(200);
        return new Session(sid(login), token(login));
    }

    Session loginOk(String email) throws IOException {
        return session(login(email, PASSWORD));
    }

    static String sid(Response r) {
        String sc = r.header("Set-Cookie");
        if (sc == null) {
            return null;
        }
        Matcher m = SID.matcher(sc);
        return m.find() ? m.group(1) : null;
    }

    static String token(Response r) {
        Matcher m = TOKEN.matcher(r.body());
        return m.find() ? m.group(1) : null;
    }

    static List<String> setCookieLines(Response r) {
        return Arrays.stream(r.raw().split("\r\n")).takeWhile(line -> !line.isEmpty())
                .filter(line -> line.regionMatches(true, 0, "Set-Cookie:", 0, "Set-Cookie:".length())).toList();
    }

    Response send(String method, String path, String sid, String token) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        if (sid != null) {
            h.put("Cookie", "__Host-bantero_sid=" + sid);
        }
        if (token != null) {
            h.put("X-CSRF-TOKEN", token);
        }
        if (method.equals("POST") && path.startsWith("/api/v1/auth/")) {
            h.put("Origin", TestPublicUrl.VALUE);
        }
        return http.send(method, path, h, null);
    }

    Response write(Session s) throws IOException {
        return send("POST", PROBE, s.sid(), s.token());
    }

    static String code(Response r) {
        Matcher m = Pattern.compile("\"code\":\"([A-Z_]+)\"").matcher(r.body());
        return m.find() ? m.group(1) : null;
    }

    /** requestId 를 뺀 본문(같은 응답인지 비교용). */
    static String bodyWithoutRequestId(Response r) {
        return r.body().replaceAll("\"requestId\":\"[^\"]*\"", "");
    }
}
