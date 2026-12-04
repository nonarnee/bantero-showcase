package com.bantero.auth;

import com.bantero.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 계정 API 의 같은 출처 검사(계약 §7 개정 R4). 비안전 메서드에만 적용한다: {@code Origin} 이 하나이고 설정의 공개 URL
 * ({@code bantero.public-url}, Host 헤더 아님)과 정확히 같아야 하며, {@code Origin} 이 없으면 {@code Sec-Fetch-Site: same-origin}
 * 이 하나 있어야 한다. 둘 다 없거나 여러 개면 거절(403 {@code CSRF_REJECTED}). 같은 출처 GET {@code /auth/me} 는 Origin 이 없어 검사하지 않는다.
 * 인터셉터라 본문 파싱·로그인 카운터보다 먼저 판정한다(거절된 요청은 실패로 계수되지 않는다). 방화벽이 헤더 값을 거절하면(제어문자) 같은 403 이다.
 */
@Component
@Profile("!local")
class SameOriginGuard implements HandlerInterceptor {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final String publicUrl;

    SameOriginGuard(@Value("${bantero.public-url}") String publicUrl) {
        this.publicUrl = publicUrl;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (SAFE_METHODS.contains(request.getMethod())) {
            return true;
        }
        boolean sameOrigin;
        try {
            List<String> origins = Collections.list(request.getHeaders("Origin"));
            if (origins.size() == 1) {
                sameOrigin = publicUrl.equals(origins.get(0));
            } else if (origins.isEmpty()) {
                List<String> site = Collections.list(request.getHeaders("Sec-Fetch-Site"));
                sameOrigin = site.size() == 1 && "same-origin".equals(site.get(0));
            } else {
                sameOrigin = false;
            }
        } catch (RequestRejectedException unreadableHeader) {
            sameOrigin = false;
        }
        if (!sameOrigin) {
            throw new ApiException(HttpStatus.FORBIDDEN, SecurityConfig.CSRF_REJECTED, SecurityConfig.CSRF_REJECTED_MESSAGE);
        }
        return true;
    }
}
