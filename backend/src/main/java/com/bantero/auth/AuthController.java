package com.bantero.auth;

import com.bantero.auth.AccountAuthentication.AccountSession;
import com.bantero.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.DeferredCsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 계정 API: 로그인·로그아웃·현재 상태(계약 §7 개정 R4·R5·R7, 백엔드 PR-1(b-2)). local 프로파일에는 없다(개발 사용자 흐름 유지).
 * 가입·재설정은 PR-1(c) 에서 더한다.
 */
@RestController
@Profile("!local")
class AuthController {

    static final String LOGIN_FAILED = "LOGIN_FAILED";
    static final String LOGIN_FAILED_MESSAGE = "이메일 또는 비밀번호가 올바르지 않아요.";

    private final AccountRepository accounts;
    private final AccountPasswords passwords;
    private final LoginAttemptLimiter limiter;
    private final AccountSessionContextRepository sessions;
    private final CsrfTokenRepository csrfTokens;
    private final CsrfTokenRequestHandler csrfHandler;
    private final Clock clock;
    private final String sessionCookieName;
    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();

    AuthController(AccountRepository accounts, AccountPasswords passwords, LoginAttemptLimiter limiter, AccountSessionContextRepository sessions,
            CsrfTokenRepository csrfTokens, CsrfTokenRequestHandler csrfHandler, Clock clock,
            @Value("${server.servlet.session.cookie.name}") String sessionCookieName) {
        this.accounts = accounts;
        this.passwords = passwords;
        this.limiter = limiter;
        this.sessions = sessions;
        this.csrfTokens = csrfTokens;
        this.csrfHandler = csrfHandler;
        this.clock = clock;
        this.sessionCookieName = sessionCookieName;
    }

    record LoginRequest(String email, String password) {}

    /** 인증 상태. 익명이면 {@code csrfToken} 은 null 이다(익명은 세션·토큰을 만들지 않는다). */
    record MeResponse(boolean authenticated, String csrfToken) {}

    /**
     * 로그인. 순서: (같은 출처 검사는 인터셉터) → 정규화 → 지연 판정 → 비밀번호 비교(인코더 정확히 1회) → 정지 확인(비밀번호가 맞은 뒤에만)
     * → 옛 세션 무효화 → 새 세션 → 세션 ID 변경 → CSRF 토큰 재발급 → 세션 저장.
     * 토큰은 새 세션을 만든 <b>뒤에</b> 저장소에서 새로 받아 핸들러에 넘긴다. 세션 전에 토큰을 건드리면 저장되지 않은 토큰이 캐시되어
     * 응답 토큰으로 쓰기가 403 이 된다(스파이크 실측). 실패 응답은 모두 같은 401 이고 세션을 만들지 않는다.
     */
    @PostMapping(AuthPaths.LOGIN)
    MeResponse login(@RequestBody(required = false) LoginRequest body, HttpServletRequest request, HttpServletResponse response) {
        String email = body == null ? null : body.email();
        String password = body == null ? null : body.password();
        Optional<String> canonical = EmailCanonicalizer.canonicalize(email);
        LoginAttemptLimiter.Attempt attempt = limiter.tryAcquire(canonical.orElse(null), request.getRemoteAddr());
        if (!attempt.allowed()) {
            throw loginFailed();
        }
        Optional<Account> account = canonical.flatMap(accounts::findByEmailCanonical);
        if (!passwords.matches(password, account.map(Account::getPasswordHash).orElse(null))) {
            throw loginFailed();
        }
        attempt.succeeded();
        Account found = account.orElseThrow();
        if (found.getSuspendedAt() != null) {
            throw new ApiException(HttpStatus.FORBIDDEN, SecurityConfig.ACCOUNT_SUSPENDED, SecurityConfig.ACCOUNT_SUSPENDED_MESSAGE);
        }

        HttpSession previous = request.getSession(false);
        if (previous != null) {
            AccountSessionContextRepository.invalidate(previous); // 이전 계정의 로그인 시각·속성을 새 세션으로 옮기지 않는다
        }
        request.getSession(true);
        request.changeSessionId();
        csrfTokens.saveToken(null, request, response); // 새 세션엔 토큰이 없어 무동작이지만, 옛 토큰이 남는 경로를 막는다
        DeferredCsrfToken fresh = csrfTokens.loadDeferredToken(request, response);
        csrfHandler.handle(request, response, fresh::get);

        AccountSession snapshot = new AccountSession(found.getId(), found.getActorId(), found.getPasswordChangedAt(), clock.instant());
        SecurityContext context = contexts.createEmptyContext();
        context.setAuthentication(new AccountAuthentication(snapshot, false));
        contexts.setContext(context);
        sessions.saveContext(context, request, response);
        return new MeResponse(true, maskedToken(request));
    }

    /** 로그아웃: 인증·CSRF 필요(보안 체인), 정지 계정도 허용(결정 H). 세션을 지우고 쿠키를 만료시킨다(__Host- 요건대로 Secure·Path=/). */
    @PostMapping(AuthPaths.LOGOUT)
    ResponseEntity<Void> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            AccountSessionContextRepository.invalidate(session);
        }
        contexts.clearContext();
        ResponseCookie expired = ResponseCookie.from(sessionCookieName, "").path("/").secure(true).httpOnly(true).sameSite("Lax").maxAge(0).build();
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, expired.toString()).build();
    }

    /** 현재 상태(R4·R7). 활성 로그인이면 쓰기에 쓸 CSRF 토큰(마스킹 값, 호출마다 다름)을 준다. 익명·정지(강등됨)는 {@code authenticated:false}. */
    @GetMapping(AuthPaths.ME)
    MeResponse me(HttpServletRequest request) {
        Authentication authentication = contexts.getContext().getAuthentication();
        if (authentication instanceof AccountAuthentication account && !account.suspended()) {
            return new MeResponse(true, maskedToken(request));
        }
        return new MeResponse(false, null);
    }

    private static String maskedToken(HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return token == null ? null : token.getToken();
    }

    private static ApiException loginFailed() {
        return new ApiException(HttpStatus.UNAUTHORIZED, LOGIN_FAILED, LOGIN_FAILED_MESSAGE);
    }
}
