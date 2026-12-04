package com.bantero.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * local 이 아닐 때의 제공자(계약 §7 개정 R5, CEO 결정 E). 로그인 세션의 활성 계정이면 그 HUMAN actor 를, 그 밖(익명·정지·세션 재확인 실패·
 * 우리 계정이 아닌 인증)에는 빈 값을 돌려준다(fail-closed: canDelete false, 쓰기 401). 정지 계정의 인증 필요 요청은 보안 계층이 먼저 403 으로 끝낸다.
 * 빈 의존성 없이 {@link SecurityContextHolder} 만 읽는다(웹 요청 밖에서는 빈 값).
 */
@Component
@Profile("!local")
class SessionCurrentUserProvider implements CurrentUserProvider {

    @Override
    public Optional<UUID> currentActorId() {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication instanceof AccountAuthentication account && !account.suspended()) {
            return Optional.of(account.actorId());
        }
        return Optional.empty();
    }
}
