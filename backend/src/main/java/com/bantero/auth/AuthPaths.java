package com.bantero.auth;

import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * 계정 API 경로(계약 §7 개정 R1·R4). 보안 체인의 공개 목록·CSRF 제외·{@link WriteAuthInterceptor} 제외가 이 상수를 함께 쓴다
 * (한쪽만 고쳐 어긋나지 않게). 가입·재설정 경로는 PR-1(c) 에서 더한다.
 */
final class AuthPaths {

    static final String LOGIN = "/api/v1/auth/login";
    static final String LOGOUT = "/api/v1/auth/logout";
    static final String ME = "/api/v1/auth/me";

    /** 계정 API 전체(같은 출처 검사 대상, 비안전 메서드만). */
    static final String ALL = "/api/v1/auth/**";

    /** 익명 허용(R1): 로그인 POST, /auth/me GET·HEAD. */
    static final RequestMatcher PUBLIC = new OrRequestMatcher(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, LOGIN),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, ME),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.HEAD, ME));

    /** CSRF 토큰 대신 같은 출처 검사로 막는 익명 쓰기(R4): 로그인 하나. */
    static final RequestMatcher CSRF_EXEMPT = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, LOGIN);

    /** 정지 계정도 허용하는 경로(결정 H): 로그아웃. 인증·CSRF 는 그대로 필요하다. */
    static final RequestMatcher SUSPENDED_ALLOWED = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, LOGOUT);

    /**
     * {@link WriteAuthInterceptor} 가 actor 를 요구하지 않는 쓰기 경로. 로그인은 익명이고, 로그아웃은 actor 가 필요 없으며
     * 정지 계정도 허용해야 한다(보안 체인이 인증·CSRF 를 보장). {@code WriteAuthApiTest} 가 같은 목록을 허용 예외로 쓴다.
     */
    static final List<String> WRITE_AUTH_EXCLUDED = List.of(LOGIN, LOGOUT);

    private AuthPaths() {}
}
