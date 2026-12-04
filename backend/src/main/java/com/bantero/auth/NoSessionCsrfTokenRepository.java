package com.bantero.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;

/**
 * 세션이 없으면 CSRF 토큰을 저장하지 않는 래퍼(ADR 0014 결정 4: 익명 응답에 Set-Cookie 없음).
 * 기본 {@code HttpSessionCsrfTokenRepository} 는 익명 POST 의 CSRF 검사 중 토큰을 저장하면서 세션을 만든다(스파이크 실측: 익명 401 에 세션 쿠키 발급).
 * 세션이 있는 요청(로그인 이후, PR-1(b))은 위임 저장소가 그대로 저장한다.
 */
final class NoSessionCsrfTokenRepository implements CsrfTokenRepository {

    private final CsrfTokenRepository delegate;

    NoSessionCsrfTokenRepository(CsrfTokenRepository delegate) {
        this.delegate = delegate;
    }

    @Override
    public CsrfToken generateToken(HttpServletRequest request) {
        return delegate.generateToken(request);
    }

    @Override
    public void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
        if (request.getSession(false) != null) {
            delegate.saveToken(token, request, response);
        }
    }

    @Override
    public CsrfToken loadToken(HttpServletRequest request) {
        return delegate.loadToken(request);
    }
}
