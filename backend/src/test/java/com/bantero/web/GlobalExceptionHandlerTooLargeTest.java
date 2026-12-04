package com.bantero.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.web.RequestSizeLimitFilter.RequestBodyTooLargeException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;

/** 본문을 읽다 상한을 넘은 예외가 감싸졌든 아니든 413 PAYLOAD_TOO_LARGE 로 응답한다(400 VALIDATION_ERROR 로 번역되지 않는다). */
class GlobalExceptionHandlerTooLargeTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    @DisplayName("직접 올라온 RequestBodyTooLargeException 은 413")
    void direct() {
        var response = handler.handleTooLarge(new RequestBodyTooLargeException());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(response.getBody().error().code()).isEqualTo("PAYLOAD_TOO_LARGE");
    }

    @Test
    @DisplayName("파서가 감싼 HttpMessageNotReadableException 도 원인 체인에 있으면 413, 아니면 400")
    void wrapped() {
        var wrapped = new HttpMessageNotReadableException("x", new RuntimeException(new RequestBodyTooLargeException()), new MockHttpInputMessage(new byte[0]));
        assertThat(handler.handleUnreadable(wrapped).getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        var plain = new HttpMessageNotReadableException("x", new RuntimeException("깨진 JSON"), new MockHttpInputMessage(new byte[0]));
        assertThat(handler.handleUnreadable(plain).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
