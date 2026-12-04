package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.RawHttp.Response;
import java.sql.Timestamp;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 세션 재확인(계약 §7 개정 R3·R5, CEO 결정 E·H): 요청마다 DB 를 다시 읽어 정지·비밀번호 변경·계정 삭제를 즉시 반영하고, DB 실패는 우리 형식 500. */
class AccountSessionHttpTest extends AuthHttpSupport {

    private static final String PUBLIC_POST = "/api/v1/posts/" + UUID.randomUUID();

    private void suspend(String canonical) {
        jdbc.sql("update accounts set suspended_at = now() where email_canonical = :e").param("e", canonical).update();
    }

    @Test
    @DisplayName("비밀번호 변경(password_changed_at 갱신) 뒤 기존 세션은 다음 요청부터 익명(401)이고, 같은 값이면(마이크로초 포함) 그대로 유지된다")
    void passwordChangeInvalidatesSession() throws Exception {
        createAccount("pw@example.com");
        Session s = loginOk("pw@example.com");
        jdbc.sql("update accounts set password_changed_at = :t where email_canonical = 'pw@example.com'").param("t", Timestamp.from(CHANGED_AT)).update();
        assertThat(write(s).status()).as("같은 값(마이크로초)이면 유지").isEqualTo(200);
        jdbc.sql("update accounts set password_changed_at = :t where email_canonical = 'pw@example.com'")
                .param("t", Timestamp.from(CHANGED_AT.plusNanos(1_000))).update();
        assertThat(write(s).status()).isEqualTo(401);
        // 무효화된 세션이라 되돌려도 다시 살아나지 않는다
        jdbc.sql("update accounts set password_changed_at = :t where email_canonical = 'pw@example.com'").param("t", Timestamp.from(CHANGED_AT)).update();
        assertThat(write(s).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("계정 행이 사라지면 세션은 익명(401)")
    void deletedAccountIsAnonymous() throws Exception {
        createAccount("gone@example.com");
        Session s = loginOk("gone@example.com");
        jdbc.sql("delete from accounts where email_canonical = 'gone@example.com'").update();
        assertThat(write(s).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("정지(R3·R5): 유효 토큰 쓰기·삭제·인증 필요 읽기는 403 ACCOUNT_SUSPENDED 이고 DB 가 바뀌지 않는다. 토큰이 없어도 정지가 CSRF 보다 먼저다")
    void suspendedAccountIsForbidden() throws Exception {
        createAccount("sus@example.com");
        Session s = loginOk("sus@example.com");
        suspend("sus@example.com");
        long before = count("comments") + count("posts") + count("ai_reply_jobs");
        assertThat(code(write(s))).isEqualTo("ACCOUNT_SUSPENDED");
        assertThat(code(send("POST", PROBE, s.sid(), null))).isEqualTo("ACCOUNT_SUSPENDED");
        assertThat(code(send("DELETE", "/api/v1/comments/" + UUID.randomUUID(), s.sid(), s.token()))).isEqualTo("ACCOUNT_SUSPENDED");
        assertThat(code(send("GET", PROBE, s.sid(), null))).isEqualTo("ACCOUNT_SUSPENDED");
        assertThat(code(send("GET", "/api/v1/ai-reply-jobs/" + UUID.randomUUID(), s.sid(), null))).isEqualTo("ACCOUNT_SUSPENDED");
        assertThat(count("comments") + count("posts") + count("ai_reply_jobs")).isEqualTo(before);
    }

    @Test
    @DisplayName("정지 계정 로그아웃(결정 H): 토큰이 있으면 204 + 쿠키 만료, 토큰이 없으면 403 CSRF_REJECTED(ACCOUNT_SUSPENDED 아님)")
    void suspendedAccountCanLogOut() throws Exception {
        createAccount("bye@example.com");
        Session s = loginOk("bye@example.com");
        suspend("bye@example.com");
        assertThat(code(send("POST", AuthPaths.LOGOUT, s.sid(), null))).isEqualTo("CSRF_REJECTED");
        Response out = send("POST", AuthPaths.LOGOUT, s.sid(), s.token());
        assertThat(out.status()).isEqualTo(204);
        assertThat(setCookieLines(out)).singleElement().asString().contains("Max-Age=0");
        assertThat(write(s).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("정지 계정의 공개 읽기·/auth/me 는 익명으로 강등되고 세션이 지워진다(그 뒤 같은 쿠키는 익명)")
    void suspendedIsAnonymousOnPublicPaths() throws Exception {
        createAccount("pub@example.com");
        Session s = loginOk("pub@example.com");
        suspend("pub@example.com");
        Response me = send("GET", AuthPaths.ME, s.sid(), null);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.body()).contains("\"authenticated\":false").doesNotContain("csrfToken\":\"");
        jdbc.sql("update accounts set suspended_at = null where email_canonical = 'pub@example.com'").update();
        assertThat(write(s).status()).as("강등 때 세션이 지워져 정지를 풀어도 다시 로그인해야 한다").isEqualTo(401);

        Session again = loginOk("pub@example.com");
        suspend("pub@example.com");
        Response read = send("GET", PUBLIC_POST, again.sid(), null);
        assertThat(read.status()).as("공개 읽기는 익명으로 처리(없는 게시글 404)").isEqualTo(404);
        assertThat(write(again).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("정지 계정 로그인: 비밀번호가 틀리면 401 LOGIN_FAILED, 맞으면 403 ACCOUNT_SUSPENDED 이고 세션을 만들지 않는다")
    void suspendedLoginRevealedOnlyAfterPassword() throws Exception {
        createAccount("frozen@example.com");
        suspend("frozen@example.com");
        assertThat(code(login("frozen@example.com", "wrong"))).isEqualTo("LOGIN_FAILED");
        Response ok = login("frozen@example.com", PASSWORD);
        assertThat(ok.status()).isEqualTo(403);
        assertThat(code(ok)).isEqualTo("ACCOUNT_SUSPENDED");
        assertThat(setCookieLines(ok)).isEmpty();
    }

    @Test
    @DisplayName("재확인 DB 실패(fail-closed): 쓰기·토큰 없는 쓰기·인증 필요 읽기·공개 읽기·/auth/me 모두 우리 형식 500 INTERNAL_ERROR(Boot 기본 형식·경로 노출 없음), 세션은 유지")
    void recheckFailureIsInternalError() throws Exception {
        createAccount("db@example.com");
        Session s = loginOk("db@example.com");
        jdbc.sql("alter table accounts rename to accounts_hidden").update();
        try {
            for (Response r : new Response[] {write(s), send("POST", PROBE, s.sid(), null), send("GET", PROBE, s.sid(), null),
                    send("GET", PUBLIC_POST, s.sid(), null), send("GET", AuthPaths.ME, s.sid(), null),
                    send("POST", AuthPaths.LOGOUT, s.sid(), s.token())}) {
                assertThat(r.status()).as(r.body()).isEqualTo(500);
                assertThat(code(r)).isEqualTo("INTERNAL_ERROR");
                assertThat(r.body()).doesNotContain("timestamp").doesNotContain("\"path\"").doesNotContain("accounts");
                assertThat(r.header("Content-Type")).startsWith("application/json");
            }
            // 세션이 없는 요청은 DB 를 읽지 않으므로 영향이 없다
            assertThat(http.send("GET", AuthPaths.ME).status()).isEqualTo(200);
        } finally {
            jdbc.sql("alter table accounts_hidden rename to accounts").update();
        }
        assertThat(write(s).status()).as("일시 장애 뒤 세션은 그대로").isEqualTo(200);
    }

    @Test
    @DisplayName("다른 계정의 세션 스냅샷과 actor 가 어긋나면(계정의 actor 가 바뀐 경우) 익명")
    void actorMismatchIsAnonymous() throws Exception {
        createAccount("swap@example.com");
        Session s = loginOk("swap@example.com");
        UUID other = UUID.randomUUID();
        jdbc.sql("insert into actors(id, kind, display_name) values (:id, 'HUMAN', 'x')").param("id", other).update();
        jdbc.sql("update accounts set actor_id = :a where email_canonical = 'swap@example.com'").param("a", other).update();
        assertThat(write(s).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("익명 응답에는 Set-Cookie 가 없다(공개 읽기·/auth/me·로그인 실패·익명 쓰기 401)")
    void anonymousResponsesSetNoCookie() throws Exception {
        assertThat(setCookieLines(http.send("GET", PUBLIC_POST))).isEmpty();
        assertThat(setCookieLines(http.send("GET", AuthPaths.ME))).isEmpty();
        assertThat(setCookieLines(login("nobody@example.com", PASSWORD))).isEmpty();
        assertThat(setCookieLines(send("POST", PROBE, null, null))).isEmpty();
        assertThat(setCookieLines(send("POST", AuthPaths.LOGOUT, null, null))).isEmpty();
    }

    @Test
    @DisplayName("세션 쿠키는 로그인 응답에서만 발급되고(세션 고정 방지: 로그인 전 쿠키 값은 쓰이지 않음)")
    void sessionFixationPrevented() throws Exception {
        createAccount("fix@example.com");
        java.util.Map<String, String> h = sameOrigin();
        h.put("Cookie", "__Host-bantero_sid=ATTACKERCHOSEN");
        Session s = session(http.send("POST", AuthPaths.LOGIN, h, json("fix@example.com", PASSWORD)));
        assertThat(s.sid()).isNotEqualTo("ATTACKERCHOSEN");
        assertThat(write(new Session("ATTACKERCHOSEN", s.token())).status()).isEqualTo(401);
    }
}
