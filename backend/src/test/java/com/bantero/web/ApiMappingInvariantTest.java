package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DatabaseTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * WriteAuthInterceptor 와 CORS 는 /api/** 에만 걸린다. 쓰기(GET·HEAD·OPTIONS 외) 가능한 매핑이 /api 밖에 생기면 둘 다 건너뛰므로,
 * 그런 매핑이 생기는 순간 이 테스트가 실패해 인터셉터·CORS 범위를 다시 보게 만든다.
 * 예외는 Spring Boot 의 /error(메서드 제한이 없다)뿐이다.
 */
class ApiMappingInvariantTest extends DatabaseTest {

    private static final Set<RequestMethod> SAFE = Set.of(RequestMethod.GET, RequestMethod.HEAD, RequestMethod.OPTIONS);

    @Autowired RequestMappingHandlerMapping mapping;

    @Test
    @DisplayName("쓰기가 가능한 모든 매핑은 /api/ 아래에 있다(예외: /error)")
    void writableMappingsAreUnderApi() {
        List<String> outside = new ArrayList<>();
        List<String> writableUnderApi = new ArrayList<>();
        for (var entry : mapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = entry.getKey();
            HandlerMethod method = entry.getValue();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            boolean writable = methods.isEmpty() || methods.stream().anyMatch(m -> !SAFE.contains(m)); // 비어 있으면 모든 메서드
            if (!writable) {
                continue;
            }
            for (String pattern : info.getPatternValues()) {
                if (pattern.startsWith("/api/")) {
                    writableUnderApi.add(pattern);
                } else if (!(pattern.equals("/error") && method.getBeanType().getName().endsWith("BasicErrorController"))) {
                    outside.add(pattern + " (" + method.getBeanType().getSimpleName() + ")");
                }
            }
        }
        assertThat(outside).as("/api 밖의 쓰기 가능 매핑").isEmpty();
        assertThat(writableUnderApi).as("스캔이 쓰기 매핑을 실제로 찾는다").contains("/api/v1/posts/{postId}/comments", "/api/v1/comments/{commentId}");
    }
}
