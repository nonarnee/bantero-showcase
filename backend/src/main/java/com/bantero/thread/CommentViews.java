package com.bantero.thread;

import com.bantero.actor.Actor;
import com.bantero.actor.ActorKind;
import com.bantero.ai.AiReplyJobRepository;
import com.bantero.ai.ModelIds;
import com.bantero.comment.Comment;
import com.bantero.comment.CommentStatus;
import com.bantero.post.PostResponse;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 댓글 엔티티를 응답 DTO 로 바꾼다. 스레드 목록과 답글 목록이 같은 Comment 형태를 쓴다(계약 §3.3). */
public final class CommentViews {

    private CommentViews() {}

    /**
     * @param parentAuthors 직접 부모 id → 작성자. 삭제된 부모의 작성자도 담는다(ADR 0004).
     * @param viewerId 현재 사용자 actor id. 없으면(local 이 아님) canDelete 는 항상 false 다.
     */
    public static ThreadListResponse.CommentView view(Comment c, Map<UUID, Actor> parentAuthors, Optional<UUID> viewerId, Set<UUID> stubJobIds) {
        UUID parentId = c.getReplyToCommentId();
        Actor parentAuthor = parentId == null ? null : parentAuthors.get(parentId);
        return new ThreadListResponse.CommentView(
                c.getId(), c.getPostId(), c.getRootCommentId(), parentId,
                parentAuthor == null ? null : author(parentAuthor),
                author(c.getAuthor()),
                c.getBody(), c.getStatus().name(), c.getCreatedAt(),
                canDelete(c, viewerId),
                generation(c, stubJobIds));
    }

    /**
     * 목록의 댓글들 중 AI 작업이 만든 것의 stub 여부를 한 번의 쿼리로 구한다. generated_by_job_id 가 있는 댓글이 없으면 쿼리하지 않는다.
     * 판정 규칙은 {@link ModelIds} 의 규약(model_id 가 stub- 로 시작)이다.
     */
    public static Set<UUID> stubJobIds(AiReplyJobRepository jobs, Collection<Comment> comments) {
        Set<UUID> jobIds = comments.stream().map(Comment::getGeneratedByJobId).filter(Objects::nonNull).collect(Collectors.toSet());
        return jobIds.isEmpty() ? Set.of() : jobs.findStubJobIds(jobIds);
    }

    private static String generation(Comment c, Set<UUID> stubJobIds) {
        return c.getGeneratedByJobId() != null && stubJobIds.contains(c.getGeneratedByJobId()) ? "STUB" : null;
    }

    /** 현재 사용자 본인(사람)의 ACTIVE 댓글만 true(계약 §3.3). 비교 대상은 댓글 자신의 작성자이며 부모 작성자가 아니다. */
    private static boolean canDelete(Comment c, Optional<UUID> viewerId) {
        Actor author = c.getAuthor();
        return viewerId.isPresent()
                && c.getStatus() == CommentStatus.ACTIVE
                && author.getKind() == ActorKind.HUMAN
                && author.getId().equals(viewerId.get());
    }

    private static PostResponse.Author author(Actor a) {
        return new PostResponse.Author(a.getId(), a.getDisplayName(), a.getKind().name(), a.getAvatarUrl());
    }
}
