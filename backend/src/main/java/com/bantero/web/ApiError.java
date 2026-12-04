package com.bantero.web;

import java.util.List;

/** 오류 응답 본문: {"error": {code, message, fieldErrors, requestId}} (IMPLEMENTATION-v01.md §6). */
public record ApiError(Body error) {

    public record Body(String code, String message, List<FieldError> fieldErrors, String requestId) {}

    public record FieldError(String field, String message) {}

    public static ApiError of(String code, String message, String requestId) {
        return of(code, message, List.of(), requestId);
    }

    public static ApiError of(String code, String message, List<FieldError> fieldErrors, String requestId) {
        return new ApiError(new Body(code, message, fieldErrors, requestId));
    }
}
