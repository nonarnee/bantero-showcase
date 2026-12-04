package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** JSON 전용 필터의 판정 규칙. 컨텍스트·DB 없이 시험한다. */
class JsonOnlyWriteFilterTest {

    private final JsonOnlyWriteFilter filter = new JsonOnlyWriteFilter();

    /** 본문을 읽으면 실패하도록 감시하는 요청. 필터는 헤더만 봐야 한다. */
    private static final class SpyRequest extends MockHttpServletRequest {
        final AtomicBoolean bodyTouched = new AtomicBoolean();

        SpyRequest(String method) {
            super(method, "/api/v1/posts/x/comments");
        }

        @Override
        public jakarta.servlet.ServletInputStream getInputStream() {
            bodyTouched.set(true);
            return super.getInputStream();
        }

        @Override
        public java.io.BufferedReader getReader() throws java.io.UnsupportedEncodingException {
            bodyTouched.set(true);
            return super.getReader();
        }

        @Override
        public String getParameter(String name) {
            bodyTouched.set(true);
            return super.getParameter(name);
        }
    }

    private record Outcome(int status, boolean passed, boolean bodyTouched, MockHttpServletResponse response) {}

    private Outcome run(SpyRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return new Outcome(response.getStatus(), chain.getRequest() != null, request.bodyTouched.get(), response);
    }

    private static SpyRequest post(String contentType, int contentLength) {
        SpyRequest r = new SpyRequest("POST");
        if (contentType != null) {
            r.addHeader("Content-Type", contentType);
        }
        r.setContent(new byte[contentLength]);
        return r;
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/json; charset=UTF-8", "Application/JSON", "APPLICATION/JSON;charset=utf-8", "application/json ; charset=utf-8"})
    @DisplayName("application/json(대소문자·파라미터 허용)만 통과한다")
    void acceptsJson(String type) throws Exception {
        Outcome o = run(post(type, 10));
        assertThat(o.passed()).isTrue();
        assertThat(o.status()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "application/x-www-form-urlencoded", "multipart/form-data; boundary=x", "text/plain", "text/plain;charset=UTF-8",
            "application/xml", "application/json5", "application/vnd.api+json", "application/*+json", "application/*", "*/*",
            "application/jsonx", "application/json; charset=bogus", "json", "", " ", "application/json, application/json"})
    @DisplayName("그 밖의 Content-Type 은 본문을 건드리지 않고 415 이고 체인에 넘기지 않는다")
    void rejectsOthers(String type) throws Exception {
        Outcome o = run(post(type, 10));
        assertThat(o.status()).isEqualTo(415);
        assertThat(o.passed()).isFalse();
        assertThat(o.bodyTouched()).isFalse();
        assertThat(o.response().getHeader("Connection")).isEqualTo("close");
    }

    @Test
    @DisplayName("415 본문은 기존 오류 형식(error.code·message·fieldErrors·requestId 필드)이고 입력 값을 되돌려 주지 않는다")
    void errorBodyShape() throws Exception {
        Outcome o = run(post("text/evil-input", 10));
        String body = o.response().getContentAsString();
        assertThat(o.response().getContentType()).startsWith("application/json");
        assertThat(body).contains("\"code\":\"UNSUPPORTED_MEDIA_TYPE\"", "\"message\":\"Unsupported Media Type\"", "\"fieldErrors\":[]", "\"requestId\"");
        assertThat(body).doesNotContain("evil");
    }

    @Test
    @DisplayName("Content-Type 이 둘이면 첫 값이 JSON 이어도 415 다")
    void duplicateContentType() throws Exception {
        SpyRequest r = post("application/json", 10);
        r.addHeader("Content-Type", "application/x-www-form-urlencoded");
        assertThat(run(r).status()).isEqualTo(415);
    }

    @Test
    @DisplayName("본문도 Content-Type 도 없는 쓰기 요청(DELETE·빈 POST)은 통과한다")
    void noBodyNoTypePasses() throws Exception {
        assertThat(run(new SpyRequest("DELETE")).passed()).isTrue();
        assertThat(run(post(null, 0)).passed()).isTrue();
    }

    @Test
    @DisplayName("본문이 있는데 Content-Type 이 없으면 415 다(Content-Length 로도, chunked 로도)")
    void bodyWithoutType() throws Exception {
        assertThat(run(post(null, 5)).status()).isEqualTo(415);
        SpyRequest chunked = post(null, 0);
        chunked.addHeader("Transfer-Encoding", "chunked");
        assertThat(run(chunked).status()).isEqualTo(415);
    }

    @Test
    @DisplayName("Content-Type 이 있으면 본문이 비어 있어도 JSON 이 아닌 값은 415 다(DELETE 의 form 포함)")
    void typeWithoutBody() throws Exception {
        SpyRequest delete = new SpyRequest("DELETE");
        delete.addHeader("Content-Type", "application/x-www-form-urlencoded");
        assertThat(run(delete).status()).isEqualTo(415);
        SpyRequest deleteJson = new SpyRequest("DELETE");
        deleteJson.addHeader("Content-Type", "application/json");
        assertThat(run(deleteJson).passed()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "OPTIONS"})
    @DisplayName("읽기·preflight 메서드는 Content-Type 과 무관하게 통과한다")
    void safeMethodsPass(String method) throws Exception {
        SpyRequest r = new SpyRequest(method);
        r.addHeader("Content-Type", "application/x-www-form-urlencoded");
        assertThat(run(r).passed()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    @DisplayName("모든 쓰기 메서드에 같은 규칙을 적용한다")
    void allWriteMethods(String method) throws Exception {
        SpyRequest r = new SpyRequest(method);
        r.addHeader("Content-Type", "multipart/form-data; boundary=x");
        assertThat(run(r).status()).isEqualTo(415);
    }

    @Test
    @DisplayName("크기 필터보다 먼저 실행된다(순서 상수)")
    void runsBeforeSizeFilter() {
        assertThat(JsonOnlyWriteFilter.ORDER).isLessThan(
                RequestSizeLimitFilter.class.getAnnotation(org.springframework.core.annotation.Order.class).value());
        assertThat(JsonOnlyWriteFilter.ORDER).isGreaterThan(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
    }

    @Test
    @DisplayName("크기 필터: 뒤쪽 필터에서 상한 초과 읽기 예외가 올라오면 413 으로 바꾼다(JSON 전용 이후에도 남겨 둔 방어)")
    void sizeFilterTranslatesEscapedOversize() throws Exception {
        RequestSizeLimitFilter sizeFilter = new RequestSizeLimitFilter(16 * 1024);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/x");
        request.addHeader("Content-Type", "application/json");
        sizeFilter.doFilter(request, response, (req, res) -> {
            throw new jakarta.servlet.ServletException(new RequestSizeLimitFilter.RequestBodyTooLargeException());
        });
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("PAYLOAD_TOO_LARGE");
    }
}
