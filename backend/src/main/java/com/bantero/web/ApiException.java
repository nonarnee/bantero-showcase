package com.bantero.web;

import java.util.List;
import org.springframework.http.HttpStatus;

/** 계약 §2 의 오류 코드를 가진 예상된 오류. 메시지는 클라이언트에 그대로 나간다. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final List<ApiError.FieldError> fieldErrors;

    public ApiException(HttpStatus status, String code, String message) {
        this(status, code, message, List.of());
    }

    /** 본문 검증 오류처럼 필드별 사유가 있는 경우(계약 §2 의 {@code fieldErrors}). */
    public ApiException(HttpStatus status, String code, String message, List<ApiError.FieldError> fieldErrors) {
        super(message);
        this.status = status;
        this.code = code;
        this.fieldErrors = List.copyOf(fieldErrors);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public List<ApiError.FieldError> fieldErrors() {
        return fieldErrors;
    }
}
