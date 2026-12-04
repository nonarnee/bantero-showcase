package com.bantero.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 쓰기 요청(GET·HEAD·OPTIONS 외)의 본문 크기 상한. 인증·본문 파싱보다 먼저 판정한다.
 * ① Content-Length 가 상한을 넘으면 본문을 읽지 않고 413. ② 길이를 모르거나(chunked) 거짓이면 입력 스트림을 세다가 넘는 순간
 * {@link RequestBodyTooLargeException} 을 던지고, 컨트롤러 안에서 난 이 예외는 GlobalExceptionHandler 가 413 으로 바꾼다.
 * 경로 조건을 두지 않는 것은 경로 정규화 차이로 /api 밖 매핑이 빠지는 것을 막기 위해서다.
 * 로그에는 requestId·메서드·선언 길이만 남긴다(경로와 본문은 공격자 입력이다).
 */
@Component
@Order(JsonOnlyWriteFilter.ORDER + 1)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    public static final String CODE = "PAYLOAD_TOO_LARGE";
    public static final String MESSAGE = "요청이 너무 커요.";
    /** 정상 최대 요청(1,000 코드 포인트를 전부 서로게이트 쌍 이스케이프: 약 12KB + JSON 구조)을 막지 않는 하한. */
    static final int MIN_LIMIT = 16 * 1024;
    static final int MAX_LIMIT = 1024 * 1024;

    private static final Logger log = LoggerFactory.getLogger(RequestSizeLimitFilter.class);
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final int limit;

    public RequestSizeLimitFilter(@Value("${bantero.request.max-body-bytes:16384}") int limit) {
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            // 0·음수를 무제한으로 읽지 않는다: 설정 실수로 방어가 꺼지는 것이 가장 위험하다.
            throw new IllegalStateException("bantero.request.max-body-bytes 는 " + MIN_LIMIT + " 이상 " + MAX_LIMIT + " 이하여야 한다.");
        }
        this.limit = limit;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (SAFE_METHODS.contains(request.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        long declared = request.getContentLengthLong();
        if (declared > limit) {
            log.warn("요청 본문이 상한을 넘어 거절했어요: method={}, declaredLength={}", request.getMethod(), declared);
            reject(response);
            return;
        }
        try {
            chain.doFilter(new CountingRequest(request, limit), response);
        } catch (IOException | ServletException e) {
            // DispatcherServlet 밖(뒤쪽 서블릿 필터: 예를 들어 DELETE 의 FormContentFilter)에서 본문을 읽다 넘으면 핸들러가 아닌 여기로 올라온다.
            if (!causedByOversize(e)) {
                throw e;
            }
            log.warn("요청 본문이 상한을 넘어 읽기를 중단했어요: method={}", request.getMethod());
            reject(response);
        }
    }

    private static boolean causedByOversize(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth < 10; t = t.getCause(), depth++) {
            if (t instanceof RequestBodyTooLargeException) {
                return true;
            }
        }
        return false;
    }

    private static void reject(HttpServletResponse response) throws IOException {
        ErrorResponseWriter.write(response, 413, CODE, MESSAGE);
    }

    /** 상한을 넘겨 읽으려 할 때 던진다. 메시지에 입력 조각을 담지 않는다. */
    public static final class RequestBodyTooLargeException extends IOException {
        public RequestBodyTooLargeException() {
            super("request body too large");
        }
    }

    private static final class CountingRequest extends HttpServletRequestWrapper {
        private final int limit;
        private ServletInputStream stream;
        private BufferedReader reader;

        CountingRequest(HttpServletRequest request, int limit) {
            super(request);
            this.limit = limit;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (reader != null) {
                throw new IllegalStateException("getReader() 를 이미 호출했다");
            }
            if (stream == null) {
                stream = new CountingStream(super.getInputStream(), limit);
            }
            return stream;
        }

        /** 기본 구현은 감싼 요청으로 위임해 세기를 우회하므로 반드시 세는 스트림 위에 만든다. */
        @Override
        public BufferedReader getReader() throws IOException {
            if (stream != null) {
                throw new IllegalStateException("getInputStream() 을 이미 호출했다");
            }
            if (reader == null) {
                String name = getCharacterEncoding();
                Charset charset = name == null ? StandardCharsets.UTF_8 : Charset.forName(name);
                reader = new BufferedReader(new InputStreamReader(new CountingStream(super.getInputStream(), limit), charset));
            }
            return reader;
        }
    }

    private static final class CountingStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final int limit;
        private long count;

        CountingStream(ServletInputStream delegate, int limit) {
            this.delegate = delegate;
            this.limit = limit;
        }

        private void add(int n) throws IOException {
            if (n > 0) {
                count += n;
                if (count > limit) {
                    throw new RequestBodyTooLargeException();
                }
            }
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b >= 0) {
                add(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = delegate.read(buf, off, len);
            add(n);
            return n;
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            delegate.setReadListener(listener);
        }
    }
}
