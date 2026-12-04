package com.bantero.web;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;

/**
 * 서블릿 필터가 DispatcherServlet 밖에서 직접 쓰는 오류 응답(ApiError 와 같은 JSON 형태). 연결은 닫아 읽지 않은 본문을 삼키지 않는다.
 * code·message 는 상수만 받는다(이스케이프하지 않는다). requestId 는 서버가 만든 UUID 다.
 * 보안 체인의 진입점·접근 거부·방화벽 거절 처리기(auth.SecurityConfig)도 같은 형식을 쓰려고 공개한다.
 */
public final class ErrorResponseWriter {

    private ErrorResponseWriter() {}

    public static void write(HttpServletResponse response, int status, String code, String message) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setHeader("Connection", "close");
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        response.getWriter().write("{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message
                + "\",\"fieldErrors\":[],\"requestId\":\"" + (requestId == null ? "" : requestId) + "\"}}");
    }
}
