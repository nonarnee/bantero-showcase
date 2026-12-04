package com.bantero.thread;

import com.bantero.actor.Actor;
import com.bantero.ai.AiReplyJobRepository;
import com.bantero.comment.Comment;
import com.bantero.comment.CommentRepository;
import com.bantero.web.ApiException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 한 스레드의 답글 목록(모든 깊이, {@code (created_at, id)} 평면 순서). 계약 §3.2.
 *
 * <p>쿼리는 최대 3개다: 원댓글 확인, 답글 페이지, (직접 부모가 원댓글도 이 페이지 안 답글도 아닐 때만) 부모 작성자 일괄 조회.
 * 부모가 이전 페이지에 있는 다음 페이지에서 나가고, 첫 페이지나 부모가 같은 페이지 안에 있으면 2개다. 삭제된 원댓글도 자리표시자로 남으므로 그 스레드의 답글은 조회된다.
 */
@Service
public class ReplyService {

    private final CommentRepository comments;
    private final AiReplyJobRepository aiJobs;

    public ReplyService(CommentRepository comments, AiReplyJobRepository aiJobs) {
        this.comments = comments;
        this.aiJobs = aiJobs;
    }

    /** 입력 검증(400) → 커서 해석(400) → 원댓글 확인(404) 순이다. */
    @Transactional(readOnly = true)
    public ReplyListResponse list(UUID rootCommentId, String cursorParam, int limit, Optional<UUID> viewerId) {
        if (limit < 1 || limit > ThreadService.MAX_LIMIT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "limit 은 1에서 " + ThreadService.MAX_LIMIT + " 사이여야 해요.");
        }
        String scope = PageCursor.repliesScope(rootCommentId);
        PageCursor cursor = (cursorParam == null || cursorParam.isEmpty()) ? null : PageCursor.decode(cursorParam, scope);

        // 없는 ID 와 원댓글이 아닌 ID(답글)는 같은 404 다(계약 §2, CEO 2026-10-29).
        Comment root = comments.findAllWithAuthorByIdIn(List.of(rootCommentId)).stream()
                .filter(c -> c.getRootCommentId() == null)
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND", "댓글을 찾을 수 없어요."));

        PageRequest page = PageRequest.of(0, limit + 1);
        List<Comment> fetched = cursor == null
                ? comments.findRepliesPage(rootCommentId, page)
                : comments.findRepliesPageAfter(rootCommentId, cursor.createdAt(), cursor.id(), page);

        boolean hasMore = fetched.size() > limit;
        List<Comment> replies = hasMore ? fetched.subList(0, limit) : fetched;
        if (replies.isEmpty()) {
            return new ReplyListResponse(List.of(), null);
        }
        Comment last = replies.get(replies.size() - 1);
        String nextCursor = hasMore ? new PageCursor(last.getCreatedAt(), last.getId()).encode(scope) : null;

        Map<UUID, Actor> parentAuthors = new HashMap<>();
        parentAuthors.put(root.getId(), root.getAuthor());
        replies.forEach(r -> parentAuthors.put(r.getId(), r.getAuthor()));
        Set<UUID> missing = replies.stream().map(Comment::getReplyToCommentId)
                .filter(id -> id != null && !parentAuthors.containsKey(id))
                .collect(Collectors.toSet());
        if (!missing.isEmpty()) {
            comments.findAllWithAuthorByIdIn(missing).forEach(c -> parentAuthors.put(c.getId(), c.getAuthor()));
        }
        Set<UUID> stubJobIds = CommentViews.stubJobIds(aiJobs, replies);
        return new ReplyListResponse(replies.stream().map(r -> CommentViews.view(r, parentAuthors, viewerId, stubJobIds)).toList(), nextCursor);
    }
}
