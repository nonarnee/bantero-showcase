package com.bantero.web;

import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 브라우저 개발 서버(Vite)용 CORS. 허용 origin 이 설정된 경우에만 매핑을 등록하므로 기본값(빈 목록)에서는 CORS 헤더가 전혀 붙지 않는다.
 * 설정은 application-local.properties 에만 둔다. 프로파일 이름은 경계가 아니라(환경변수로 어디서든 켤 수 있다) 값 자체를 부팅 때 검사한다:
 * http + localhost/127.0.0.1 + 선택 포트만 허용하고, 와일드카드·경로·후행 슬래시·대문자는 고쳐 주지 않고 거절한다(설정 실수를 드러낸다).
 */
@Configuration
class CorsConfig implements WebMvcConfigurer {

    private static final Pattern LOOPBACK_ORIGIN = Pattern.compile("http://(localhost|127\\.0\\.0\\.1)(:[0-9]{1,5})?");

    private final List<String> allowedOrigins;

    CorsConfig(@Value("${bantero.cors.allowed-origins:}") List<String> allowedOrigins) {
        this.allowedOrigins = validated(allowedOrigins);
    }

    static List<String> validated(List<String> origins) {
        for (String origin : origins) {
            if (!LOOPBACK_ORIGIN.matcher(origin).matches()) {
                // 메시지에 설정 값을 담지 않는다(DevUserGuard 와 같은 규칙).
                throw new IllegalStateException(
                        "bantero.cors.allowed-origins 는 http://localhost[:포트] 또는 http://127.0.0.1[:포트] 형식(소문자, 경로 없음)만 허용한다.");
            }
        }
        return List.copyOf(origins);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        if (allowedOrigins.isEmpty()) {
            return;
        }
        registry.addMapping("/api/**")
                .allowedOrigins(allowedOrigins.toArray(String[]::new))
                .allowedMethods("GET", "POST", "DELETE", "OPTIONS")
                .allowedHeaders("Content-Type", "Idempotency-Key")
                .exposedHeaders(RequestIdFilter.HEADER)
                .allowCredentials(false)
                .maxAge(600);
    }
}
