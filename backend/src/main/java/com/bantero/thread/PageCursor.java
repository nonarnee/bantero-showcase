package com.bantero.thread;

import com.bantero.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * 목록 커서(계약 §3.2): 마지막으로 반환한 행의 {@code (created_at, id)} 와 조회 범위(scope)를 담은 불투명 값이다.
 *
 * <p>형식은 {@code v1.<scope>.<epochMicros>.<uuid>} 를 Base64url(패딩 없음)로 인코딩한 것이다. scope 는 커서를 만든 조회와 같은
 * 조회에서만 쓸 수 있게 한다(게시글·작성자 종류 필터, 답글은 원댓글). 서명하지 않는다: 비밀이 아니고, 위조해도 읽을 수 있는 범위가 늘지 않는다.
 * {@code created_at} 은 마이크로초까지 담는다. 밀리초로 줄이면 같은 밀리초의 행이 중복된다(계약 §3.2, T6d).
 */
record PageCursor(Instant createdAt, UUID id) {

    private static final String VERSION = "v1";
    private static final int MAX_LENGTH = 200;
    private static final long MICROS_PER_SECOND = 1_000_000L;

    static String rootsScope(UUID postId, String kindFilter) {
        return "ROOTS:" + postId + ":" + kindFilter;
    }

    static String repliesScope(UUID rootCommentId) {
        return "REPLIES:" + rootCommentId;
    }

    /** DB 에서 읽은 값(마이크로초 정밀도)으로만 만든다. */
    String encode(String scope) {
        long micros = Math.addExact(Math.multiplyExact(createdAt.getEpochSecond(), MICROS_PER_SECOND), createdAt.getNano() / 1000);
        String raw = String.join(".", VERSION, scope, Long.toString(micros), id.toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** 해석할 수 없거나 다른 조회(scope)에서 만든 커서는 400 INVALID_CURSOR. */
    static PageCursor decode(String cursor, String expectedScope) {
        try {
            if (cursor.length() > MAX_LENGTH) {
                throw invalid();
            }
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = raw.split("\\.", -1);
            if (parts.length != 4 || !VERSION.equals(parts[0]) || !expectedScope.equals(parts[1])) {
                throw invalid();
            }
            long micros = Long.parseLong(parts[2]);
            if (micros < 0) {
                throw invalid();
            }
            Instant at = Instant.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND), Math.floorMod(micros, MICROS_PER_SECOND) * 1000);
            UUID id = UUID.fromString(parts[3]);
            if (!id.toString().equals(parts[3])) {
                throw invalid();
            }
            return new PageCursor(at, id);
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "커서가 올바르지 않아요. 처음부터 다시 조회해 주세요.");
    }
}
