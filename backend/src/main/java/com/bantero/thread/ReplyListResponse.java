package com.bantero.thread;

import java.util.List;

/** GET /comments/{rootCommentId}/replies 응답. {@code items} 는 스레드 목록의 {@code replies} 원소와 같은 Comment 다. */
public record ReplyListResponse(List<ThreadListResponse.CommentView> items, String nextCursor) {}
