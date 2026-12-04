package com.bantero.comment;

import com.bantero.ai.AiReplyView;
import com.bantero.auth.CurrentUserProvider;
import com.bantero.thread.ThreadListResponse;
import com.bantero.web.ApiException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** POST /api/v1/posts/{postId}/comments (계약 §3.5). 클라이언트는 본문과 replyToCommentId 만 보낸다. 작성자·루트는 서버가 정한다. */
@RestController
@RequestMapping("/api/v1/posts")
public class CommentCreateController {

    /** UUID.fromString 은 {@code 1-1-1-1-1} 같은 비정규 형식도 받으므로 36자 정규 형식인지 먼저 확인한다. */
    private static final Pattern UUID_FORM =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    public record Request(String body, UUID replyToCommentId) {}

    /** 트리거가 아니면 aiReply 는 null(ADR 0009). */
    public record Response(ThreadListResponse.CommentView comment, AiReplyView aiReply) {}

    private final CommentCreateService service;
    private final CurrentUserProvider currentUser;

    public CommentCreateController(CommentCreateService service, CurrentUserProvider currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @PostMapping("/{postId}/comments")
    public ResponseEntity<Response> create(
            @PathVariable UUID postId,
            @RequestHeader(name = "Idempotency-Key", required = false) String keyHeader,
            @RequestBody(required = false) Request request) {
        UUID actorId = currentUser.requireActorId();
        UUID key = parseKey(keyHeader);
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "요청 형식이 올바르지 않아요.");
        }
        NormalizedBody body = CommentBody.parse(request.body());
        var result = service.create(actorId, postId, key, body, request.replyToCommentId());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(new Response(result.comment(), result.aiReply()));
    }

    private static UUID parseKey(String header) {
        if (header == null || header.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_MISSING", "Idempotency-Key 헤더가 필요해요.");
        }
        if (!UUID_FORM.matcher(header).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_INVALID", "Idempotency-Key 는 UUID 형식이어야 해요.");
        }
        return UUID.fromString(header);
    }
}
