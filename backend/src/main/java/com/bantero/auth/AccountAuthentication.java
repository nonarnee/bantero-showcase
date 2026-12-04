package com.bantero.auth;

import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/**
 * 세션 재확인을 통과한 우리 계정의 인증. 요청마다 {@link AccountSessionContextRepository} 가 DB 를 다시 읽고 만든다.
 * {@code suspended} 면 보안 계층이 공개 목록·로그아웃 밖에서 403 {@code ACCOUNT_SUSPENDED} 로 끝내고,
 * {@link SessionCurrentUserProvider} 는 actor 를 돌려주지 않는다(계약 R5 의 "정지" 상태, CEO 결정 E).
 * 이름(principal)은 계정 id 다. 이메일·비밀번호는 담지 않는다.
 */
final class AccountAuthentication extends AbstractAuthenticationToken {

    @Serial
    private static final long serialVersionUID = 1L;

    private final AccountSession session;
    private final boolean suspended;

    AccountAuthentication(AccountSession session, boolean suspended) {
        super(List.of());
        this.session = session;
        this.suspended = suspended;
        setAuthenticated(true);
    }

    AccountSession session() {
        return session;
    }

    UUID actorId() {
        return session.actorId();
    }

    boolean suspended() {
        return suspended;
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public Object getPrincipal() {
        return session.accountId().toString();
    }

    /**
     * 세션에 저장하는 값. DB 에서 읽은 {@code password_changed_at}(마이크로초)과 로그인 시각을 담는다.
     * 인메모리 세션이라 직렬화되지 않지만 컨테이너 규약상 직렬화 가능하게 둔다.
     */
    record AccountSession(UUID accountId, UUID actorId, Instant passwordChangedAt, Instant loginAt) implements Serializable {}
}
