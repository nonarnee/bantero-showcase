package com.bantero.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 쓰기 API 는 JSON 전용이다(계약 §2·§7). 본문이 있거나 Content-Type 이 있는 쓰기 요청(GET·HEAD·OPTIONS 외)은
 * Content-Type 이 정확히 하나이고 {@code application/json} 이어야 하며, 아니면 본문을 읽기 전에 415 로 거절한다.
 * form·multipart 는 이 필터를 지나지 못하므로 Tomcat 의 파라미터·파트 파서와 FormContentFilter 가 본문을 읽지 않는다
 * (그 경로는 크기 상한 래퍼를 거치지 않아 chunked 큰 form 이 500 을 냈다). 본문은 읽지도 버퍼링하지도 않고 헤더만 본다.
 * 본문도 Content-Type 도 없는 요청(DELETE 등)은 통과한다. 크기 상한 필터·인증보다 먼저 판정한다.
 * 별도 파일 업로드 API 를 추가할 때는 그 경로를 {@link #requiresJson} 과 크기 상한 양쪽에서 명시적으로 예외 처리한다(설정 키는 두지 않는다).
 * 경로 조건을 두지 않는 것은 경로 정규화 차이로 매핑이 빠지는 것을 막기 위해서다. 로그에는 메서드만 남긴다(Content-Type 값은 공격자 입력).
 */
@Component
@Order(JsonOnlyWriteFilter.ORDER)
public class JsonOnlyWriteFilter extends OncePerRequestFilter {

    /** RequestIdFilter(HIGHEST_PRECEDENCE) 바로 뒤, 크기 상한 필터 앞. */
    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 1;
    public static final String CODE = "UNSUPPORTED_MEDIA_TYPE"; // Spring 이 내던 415 와 같은 code·message
    public static final String MESSAGE = "Unsupported Media Type";

    private static final Logger log = LoggerFactory.getLogger(JsonOnlyWriteFilter.class);
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (requiresJson(request) && !acceptable(request)) {
            log.warn("JSON 이 아닌 쓰기 요청을 거절했어요: method={}", request.getMethod());
            ErrorResponseWriter.write(response, 415, CODE, MESSAGE);
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean requiresJson(HttpServletRequest request) {
        return !SAFE_METHODS.contains(request.getMethod());
    }

    private static boolean acceptable(HttpServletRequest request) {
        var values = Collections.list(request.getHeaders("Content-Type"));
        if (values.isEmpty()) {
            return !hasBody(request); // 본문도 타입도 없는 요청은 통과
        }
        if (values.size() != 1) {
            return false;
        }
        try {
            return MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(values.get(0)));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    /** Content-Length 가 0 보다 크거나(거짓일 수 있다) Transfer-Encoding 이 있으면 본문이 있는 것으로 본다. */
    private static boolean hasBody(HttpServletRequest request) {
        return request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
    }
}
