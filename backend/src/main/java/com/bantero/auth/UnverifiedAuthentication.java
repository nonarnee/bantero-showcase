package com.bantero.auth;

import java.io.Serial;
import java.util.List;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/**
 * 세션 재확인 중 DB 조회가 실패한 요청의 표지(fail-closed). 인증된 것으로 취급하지 않고({@code isAuthenticated()=false}),
 * 인가가 모든 요청을 거부하며 접근 거부 처리기가 다른 판정보다 먼저 500 {@code INTERNAL_ERROR} 로 응답한다.
 * 예외를 필터 밖으로 던지면 Boot 기본 오류 형식(경로 노출)이 나가므로 이렇게 바꾼다(스파이크 실측). 일시 장애라 세션은 지우지 않는다.
 */
final class UnverifiedAuthentication extends AbstractAuthenticationToken {

    @Serial
    private static final long serialVersionUID = 1L;

    UnverifiedAuthentication() {
        super(List.of());
        setAuthenticated(false);
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public Object getPrincipal() {
        return "unverified";
    }
}
