package com.bantero.web;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final int MAX_CAUSE_DEPTH = 10;

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> handleApi(ApiException e) {
        return ResponseEntity.status(e.status()).body(ApiError.of(e.code(), e.getMessage(), e.fieldErrors(), MDC.get(RequestIdFilter.MDC_KEY)));
    }

    /** 깨진 JSON·잘못된 필드 형식. 파서의 메시지에는 입력 조각이 들어갈 수 있어 응답·로그에 담지 않는다. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> handleUnreadable(HttpMessageNotReadableException e) {
        if (causedByOversizeBody(e)) { // 길이를 모르는(chunked) 본문이 상한을 넘으면 파서가 IO 예외를 감싸 올린다
            return body(HttpStatus.PAYLOAD_TOO_LARGE, RequestSizeLimitFilter.CODE, RequestSizeLimitFilter.MESSAGE);
        }
        return body(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "요청 형식이 올바르지 않아요.");
    }

    private static boolean causedByOversizeBody(Throwable e) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;
        for (Throwable t = e; t != null && seen.add(t) && depth < MAX_CAUSE_DEPTH; t = t.getCause(), depth++) {
            if (t instanceof RequestSizeLimitFilter.RequestBodyTooLargeException) {
                return true;
            }
        }
        return false;
    }

    /** 컨트롤러가 본문을 직접 읽다가(예: {@code @RequestBody String}) 상한을 넘으면 파서의 감싸기 없이 올라온다. */
    @ExceptionHandler(RequestSizeLimitFilter.RequestBodyTooLargeException.class)
    ResponseEntity<ApiError> handleTooLarge(RequestSizeLimitFilter.RequestBodyTooLargeException e) {
        return body(HttpStatus.PAYLOAD_TOO_LARGE, RequestSizeLimitFilter.CODE, RequestSizeLimitFilter.MESSAGE);
    }

    /** 경로 변수 형식 오류(UUID 가 아님 등). 입력 값은 응답에 되돌려 주지 않는다. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ApiError> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return body(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "요청 형식이 올바르지 않아요.");
    }

    /**
     * 예상하지 못한 오류. 없는 경로(404)·허용되지 않는 메서드(405)처럼 Spring 이 이미 상태를 정한 오류({@link ErrorResponse})는
     * 그 상태를 쓰고, 나머지는 500 으로 처리한다. 500 의 상세는 서버 로그에만 남기고 응답에는 내보내지 않는다.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> handleUnexpected(Exception e) {
        if (e instanceof ErrorResponse er) {
            HttpStatus status = HttpStatus.valueOf(er.getStatusCode().value());
            return body(status, status.name(), status.getReasonPhrase());
        }
        log.error("처리되지 않은 오류: {}", describe(e));
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "일시적인 오류가 발생했어요. 잠시 후 다시 시도해 주세요.");
    }

    /**
     * 예외 메시지와 스택 트레이스는 로그에 남기지 않는다. DB 오류의 상세(Failing row contains …)에 댓글 본문이 들어갈 수 있기 때문이다(계약 §7).
     * 대신 원인 체인의 클래스 이름, SQLState, 처음 나타나는 앱 코드 위치만 남긴다.
     */
    static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        String appFrame = null;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>()); // 순환 cause(A→B→A) 방어
        int depth = 0;
        for (Throwable t = e; t != null && seen.add(t) && depth < MAX_CAUSE_DEPTH; t = t.getCause(), depth++) {
            if (sb.length() > 0) {
                sb.append(" <- ");
            }
            sb.append(t.getClass().getName());
            if (t instanceof SQLException sql) {
                sb.append("[SQLState=").append(sql.getSQLState()).append(']');
            }
            if (appFrame == null) {
                appFrame = firstAppFrame(t.getStackTrace());
            }
        }
        return appFrame == null ? sb.toString() : sb + " at " + appFrame;
    }

    private static String firstAppFrame(StackTraceElement[] frames) {
        for (StackTraceElement f : frames) {
            if (f.getClassName().startsWith("com.bantero.")) {
                return f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber();
            }
        }
        return null;
    }

    private static ResponseEntity<ApiError> body(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ApiError.of(code, message, MDC.get(RequestIdFilter.MDC_KEY)));
    }
}
