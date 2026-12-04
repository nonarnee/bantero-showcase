package com.bantero.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 개발 사용자 제공자(local 프로파일 전용). 설정 {@code bantero.dev-user.id} 의 actor 하나를 항상 현재 사용자로 돌려준다.
 * 설정이 없거나 비었거나 UUID 형식이 아니면 부팅이 실패한다. DB 에 그 actor 가 있는지는 확인하지 않는다(시드가 만든다. 없으면 canDelete 가 false 이고 댓글 등록은 401 이다).
 * 가드({@link DevUserGuard})를 통과하지 못하면 이 빈은 만들어지지 않는다.
 * {@code @Lazy(false)}: spring.main.lazy-initialization=true 여도 가드가 부팅 때 실행돼야 한다(첫 요청까지 밀리지 않게).
 */
@Component
@Lazy(false)
@Profile(DevUserGuard.PROFILE)
class DevCurrentUserProvider implements CurrentUserProvider {

    private final UUID devUserId;

    DevCurrentUserProvider(Environment environment, @Value("${bantero.dev-user.id}") UUID devUserId) {
        DevUserGuard.verify(environment);
        if (devUserId == null) { // 빈 값은 Spring 이 null 로 변환한다. 조용히 통과시키지 않는다.
            throw new IllegalStateException("bantero.dev-user.id 가 비어 있어요.");
        }
        this.devUserId = devUserId;
    }

    @Override
    public Optional<UUID> currentActorId() {
        return Optional.of(devUserId);
    }
}
