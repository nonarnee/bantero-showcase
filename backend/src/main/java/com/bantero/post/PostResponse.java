package com.bantero.post;

import java.time.Instant;
import java.util.UUID;

/** GET /posts/{postId} 응답 (계약 §3.1). 필드 이름은 JSON 키와 같다. {@code source} 는 2단계에서 항상 null 이라 형태를 정하지 않았다. */
public record PostResponse(
        UUID id,
        String title,
        String category,
        String body,
        boolean isSample,
        Author author,
        Object source,
        Instant createdAt,
        CommentCounts commentCounts,
        ThreadCounts threadCounts) {

    public record Author(UUID id, String name, String kind, String avatarUrl) {}

    public record CommentCounts(long human, long ai, long total) {}

    public record ThreadCounts(long all, long human, long ai) {}
}
