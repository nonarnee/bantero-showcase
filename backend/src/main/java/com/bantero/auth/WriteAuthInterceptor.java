package com.bantero.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 안전하지 않은 메서드(GET·HEAD·OPTIONS 외)는 사용자가 없으면 401 로 거절한다(계약 §7).
 * 컨트롤러·인자 해석·본문 파싱보다 먼저 실행되므로, 새 쓰기 매핑을 추가해도 이 검사를 빠뜨릴 수 없다.
 */
class WriteAuthInterceptor implements HandlerInterceptor {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final CurrentUserProvider users;

    WriteAuthInterceptor(CurrentUserProvider users) {
        this.users = users;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!SAFE_METHODS.contains(request.getMethod())) {
            users.requireActorId();
        }
        return true;
    }
}
