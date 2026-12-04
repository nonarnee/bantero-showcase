package com.bantero.idempotency;

import com.bantero.comment.NormalizedBody;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/**
 * 댓글 등록 요청의 멱등성 해시(계약 §4). 같은 요청이면 같은 32바이트, 다른 요청이면 다른 값이어야 한다.
 * 입력은 고정 직렬화다: 버전 태그, postId(소문자 36자), 정규화한 본문, replyToCommentId(없음 0x00 / 있음 0x01 + 36자)를
 * 각각 4바이트 길이(big-endian) + UTF-8 바이트로 잇는다. 길이 접두라서 필드 경계가 모호하지 않다.
 * 액터는 넣지 않는다(키가 액터 범위이므로). 본문은 {@link NormalizedBody}(서버 정규화 결과)만 받는다.
 */
public final class RequestHash {

    static final String VERSION = "bantero.comment.v1";

    private RequestHash() {}

    public static byte[] ofComment(UUID postId, NormalizedBody body, UUID replyToCommentId) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        field(out, VERSION);
        field(out, postId.toString());
        field(out, body.value());
        if (replyToCommentId == null) {
            field(out, "\u0000");
        } else {
            field(out, "\u0001" + replyToCommentId);
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(out.toByteArray());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 을 쓸 수 없어요.", e);
        }
    }

    private static void field(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(new byte[] {(byte) (bytes.length >>> 24), (byte) (bytes.length >>> 16), (byte) (bytes.length >>> 8), (byte) bytes.length});
        out.writeBytes(bytes);
    }
}
