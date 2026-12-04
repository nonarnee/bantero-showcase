package com.bantero.thread;

import com.bantero.post.PostResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** GET /posts/{postId}/threads 응답 (계약 §3.2·§3.3). 필드 이름은 JSON 키와 같다. */
public record ThreadListResponse(List<Item> items, String nextCursor) {

    public record Item(CommentView root, List<CommentView> replies, long replyCount, String nextRepliesCursor) {}

    /** {@code replyToAuthor} 는 부모가 삭제돼도 부모 작성자를 담는다(ADR 0004). 프런트 목업은 숨기므로 연동 단계에서 확인한다. */
    public record CommentView(
            UUID id,
            UUID postId,
            UUID rootCommentId,
            UUID replyToCommentId,
            PostResponse.Author replyToAuthor,
            PostResponse.Author author,
            String body,
            String status,
            Instant createdAt,
            boolean canDelete,
            String generation) {}
}
