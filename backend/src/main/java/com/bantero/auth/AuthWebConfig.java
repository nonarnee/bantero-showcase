package com.bantero.auth;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * MVC 인터셉터. 계정 API 의 같은 출처 검사({@link SameOriginGuard}, local 이 아닌 프로파일만)가 먼저, 그다음 쓰기 사용자 검사다.
 * {@link WriteAuthInterceptor} 는 로그인(익명)·로그아웃(actor 불필요, 정지 계정 허용)을 제외한다({@link AuthPaths#WRITE_AUTH_EXCLUDED}).
 * 그 두 경로의 인증·CSRF 는 보안 체인이 판정한다.
 */
@Configuration
class AuthWebConfig implements WebMvcConfigurer {

    private final CurrentUserProvider users;
    private final ObjectProvider<SameOriginGuard> sameOrigin;

    AuthWebConfig(CurrentUserProvider users, ObjectProvider<SameOriginGuard> sameOrigin) {
        this.users = users;
        this.sameOrigin = sameOrigin;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        sameOrigin.ifAvailable(guard -> registry.addInterceptor(guard).addPathPatterns(AuthPaths.ALL));
        registry.addInterceptor(new WriteAuthInterceptor(users)).addPathPatterns("/api/**").excludePathPatterns(AuthPaths.WRITE_AUTH_EXCLUDED);
    }
}
