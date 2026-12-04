package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bantero.web.RequestSizeLimitFilter.RequestBodyTooLargeException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 필터 단위 시험: 설정 범위, Content-Length 선검사, 길이를 모르는 본문의 세기(getInputStream·getReader 둘 다). */
class RequestSizeLimitFilterTest {

    private static final int LIMIT = 16 * 1024;

    /** Content-Length 를 모르는(chunked) 요청처럼 보이게 한다. */
    private static MockHttpServletRequest unknownLength(String method, byte[] content) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/v1/x") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.setContent(content);
        return request;
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 1, 16 * 1024 - 1, 1024 * 1024 + 1, Integer.MAX_VALUE})
    @DisplayName("상한 설정이 범위(16KiB~1MiB) 밖이면 부팅 실패(0·음수를 무제한으로 읽지 않는다)")
    void rejectsBadLimit(int limit) {
        assertThatThrownBy(() -> new RequestSizeLimitFilter(limit)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Content-Length 가 상한 이하면 통과, 초과면 본문을 읽지 않고 413 이다(경계 ±1)")
    void contentLengthPrecheck() throws Exception {
        var filter = new RequestSizeLimitFilter(LIMIT);
        for (int size : new int[] {LIMIT, LIMIT + 1}) {
            var request = new MockHttpServletRequest("POST", "/api/v1/x");
            request.setContent(new byte[size]);
            var response = new MockHttpServletResponse();
            var reached = new AtomicBoolean();
            filter.doFilter(request, response, (req, res) -> reached.set(true));
            assertThat(reached.get()).as("size=" + size).isEqualTo(size == LIMIT);
            if (size > LIMIT) {
                assertThat(response.getStatus()).isEqualTo(413);
                assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("\"code\":\"PAYLOAD_TOO_LARGE\"").contains("\"requestId\"");
                assertThat(response.getHeader("Connection")).isEqualTo("close");
            }
        }
    }

    @Test
    @DisplayName("GET·HEAD·OPTIONS 는 큰 Content-Length 여도 건드리지 않는다")
    void safeMethodsPass() throws Exception {
        var filter = new RequestSizeLimitFilter(LIMIT);
        for (String method : new String[] {"GET", "HEAD", "OPTIONS"}) {
            var request = new MockHttpServletRequest(method, "/api/v1/x");
            request.setContent(new byte[LIMIT * 4]);
            var reached = new AtomicBoolean();
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> reached.set(true));
            assertThat(reached.get()).as(method).isTrue();
        }
    }

    @Test
    @DisplayName("길이를 모르는 본문: getInputStream 으로 상한까지는 읽히고 +1 바이트에서 예외")
    void streamCounting() throws Exception {
        var filter = new RequestSizeLimitFilter(LIMIT);
        var ok = new AtomicBoolean();
        filter.doFilter(unknownLength("POST", new byte[LIMIT]), new MockHttpServletResponse(), (req, res) -> {
            assertThat(req.getInputStream().readAllBytes()).hasSize(LIMIT);
            ok.set(true);
        });
        assertThat(ok.get()).isTrue();
        filter.doFilter(unknownLength("POST", new byte[LIMIT + 1]), new MockHttpServletResponse(), (req, res) ->
                assertThatThrownBy(() -> req.getInputStream().readAllBytes()).isInstanceOf(RequestBodyTooLargeException.class));
    }

    @Test
    @DisplayName("길이를 모르는 본문: getReader 도 세어진다(기본 위임이면 우회됨) — 한 바이트 단위·배열 읽기 모두")
    void readerCounting() throws Exception {
        var filter = new RequestSizeLimitFilter(LIMIT);
        filter.doFilter(unknownLength("DELETE", "a".repeat(LIMIT + 1).getBytes(StandardCharsets.UTF_8)), new MockHttpServletResponse(), (req, res) ->
                assertThatThrownBy(() -> {
                    var reader = req.getReader();
                    char[] buf = new char[512];
                    while (reader.read(buf) != -1) {
                        // 끝까지 읽는다
                    }
                }).isInstanceOf(RequestBodyTooLargeException.class));
        filter.doFilter(unknownLength("POST", "a".repeat(LIMIT).getBytes(StandardCharsets.UTF_8)), new MockHttpServletResponse(), (req, res) ->
                assertThat(req.getReader().lines().mapToInt(String::length).sum()).isEqualTo(LIMIT));
    }

    @Test
    @DisplayName("getInputStream 과 getReader 를 함께 부르면 서블릿 규약대로 IllegalStateException")
    void mixingIsRejected() throws Exception {
        var filter = new RequestSizeLimitFilter(LIMIT);
        filter.doFilter(unknownLength("POST", new byte[10]), new MockHttpServletResponse(), (req, res) -> {
            req.getInputStream();
            assertThatThrownBy(req::getReader).isInstanceOf(IllegalStateException.class);
        });
        filter.doFilter(unknownLength("POST", new byte[10]), new MockHttpServletResponse(), (req, res) -> {
            req.getReader();
            assertThatThrownBy(req::getInputStream).isInstanceOf(IllegalStateException.class);
        });
    }
}
