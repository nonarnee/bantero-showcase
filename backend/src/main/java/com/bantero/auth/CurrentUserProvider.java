package com.bantero.auth;

import com.bantero.web.ApiException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * 요청을 보낸 사용자(작성자 actor)의 id. 요청 헤더·본문·쿼리의 값을 신뢰하지 않는다(계약 §2).
 * 지금은 개발 사용자 하나뿐이고, 실제 인증이 생기면 이 인터페이스의 구현만 바꾼다. 서비스는 이 인터페이스를 직접 부르지 않고
 * 컨트롤러가 구한 값을 인자로 받는다(요청 스레드 밖에서는 사용자가 없고, 서비스 시그니처가 인증 방식에 묶이지 않게 한다).
 */
public interface CurrentUserProvider {

    /** 사용자를 알 수 없으면 비어 있다. 비어 있으면 사용자 전용 동작(canDelete, 쓰기)은 모두 거절되는 쪽(fail-closed)이다. */
    Optional<UUID> currentActorId();

    /** 쓰기 동작용: 사용자가 없으면 401 {@code UNAUTHENTICATED}. 컨트롤러가 {@code Optional.get()} 으로 500 을 내지 않게 한다(계약 §7). */
    default UUID requireActorId() {
        return currentActorId().orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요해요."));
    }
}
