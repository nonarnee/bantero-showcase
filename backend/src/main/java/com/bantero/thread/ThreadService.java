package com.bantero.thread;

import com.bantero.actor.Actor;
import com.bantero.ai.AiReplyJobRepository;
import com.bantero.actor.ActorKind;
import com.bantero.comment.Comment;
import com.bantero.comment.CommentRepository;
import com.bantero.comment.RootReplyCount;
import com.bantero.post.PostRepository;
import com.bantero.web.ApiException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
 * 스레드(원댓글 + 처음 20개 답글) 목록. 계약 §3.2·§3.3.
 *
 * <p>쿼리 수는 원댓글 수와 무관하다: 보통 5개(게시글 확인, 원댓글, 답글 id, 답글 엔티티, 답글 수). 빈 목록은 2개, 답글이 없으면 4개, 부모가 처음 20개 밖일 때만 +1(최대 6개).
 * 여러 쿼리가 같은 스냅샷이 아니므로 {@code replyCount} 와 {@code replies} 가 동시 삽입으로 잠시 어긋날 수 있다(READ COMMITTED, 계약 §3.2).
 */
@Service
public class ThreadService {

    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;
    static final int REPLIES_PER_THREAD = 20;

    private final PostRepository posts;
    private final CommentRepository comments;
    private final AiReplyJobRepository aiJobs;

    public ThreadService(PostRepository posts, CommentRepository comments, AiReplyJobRepository aiJobs) {
        this.posts = posts;
        this.comments = comments;
        this.aiJobs = aiJobs;
    }

    /** 입력 검증(400) → 커서 해석(400) → 게시글 확인(404) 순이다. 존재하지 않는 게시글에 대해 DB 를 읽기 전에 거절할 수 있는 것은 먼저 거절한다. */
    @Transactional(readOnly = true)
    public ThreadListResponse list(UUID postId, ActorKind authorKind, String cursorParam, int limit, Optional<UUID> viewerId) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "limit 은 1에서 " + MAX_LIMIT + " 사이여야 해요.");
        }
        String scope = PageCursor.rootsScope(postId, authorKind == null ? "ALL" : authorKind.name());
        PageCursor cursor = (cursorParam == null || cursorParam.isEmpty()) ? null : PageCursor.decode(cursorParam, scope);

        if (!posts.existsById(postId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "POST_NOT_FOUND", "게시글을 찾을 수 없어요.");
        }

        List<ActorKind> kinds = authorKind == null ? List.of(ActorKind.HUMAN, ActorKind.AI) : List.of(authorKind);
        PageRequest page = PageRequest.of(0, limit + 1);
        List<Comment> fetched = cursor == null
                ? comments.findRootsPage(postId, kinds, page)
                : comments.findRootsPageAfter(postId, kinds, cursor.createdAt(), cursor.id(), page);

        boolean hasMore = fetched.size() > limit;
        List<Comment> roots = hasMore ? fetched.subList(0, limit) : fetched;
        if (roots.isEmpty()) {
            return new ThreadListResponse(List.of(), null);
        }
        String nextCursor = hasMore ? cursorOf(roots.get(roots.size() - 1), scope) : null;

        List<UUID> rootIds = roots.stream().map(Comment::getId).toList();
        // 답글 id 쿼리가 돌려준 순서를 그대로 쓴다. Java 로 다시 정렬하지 않는다.
        List<UUID> replyIds = comments.findFirstReplyIds(rootIds, REPLIES_PER_THREAD);
        Map<UUID, Comment> byId = new HashMap<>();
        roots.forEach(r -> byId.put(r.getId(), r));
        if (!replyIds.isEmpty()) {
            comments.findAllWithAuthorByIdIn(replyIds).forEach(c -> byId.put(c.getId(), c));
        }
        Map<UUID, Long> counts = comments.countRepliesByRoot(rootIds).stream()
                .collect(Collectors.toMap(RootReplyCount::rootId, RootReplyCount::count));

        Map<UUID, List<Comment>> repliesByRoot = new LinkedHashMap<>();
        for (UUID id : replyIds) {
            Comment reply = byId.get(id);
            repliesByRoot.computeIfAbsent(reply.getRootCommentId(), k -> new ArrayList<>()).add(reply);
        }

        Map<UUID, Actor> parentAuthors = parentAuthors(byId, repliesByRoot);
        Set<UUID> stubJobIds = CommentViews.stubJobIds(aiJobs, byId.values());

        List<ThreadListResponse.Item> items = new ArrayList<>();
        for (Comment root : roots) {
            List<Comment> replies = repliesByRoot.getOrDefault(root.getId(), List.of());
            long replyCount = counts.getOrDefault(root.getId(), 0L);
            // 삭제도 소프트 삭제라 replyCount 는 줄지 않는다: replyCount > 반환 개수 ⇔ 더 있다.
            String nextReplies = (replyCount > replies.size() && !replies.isEmpty())
                    ? cursorOf(replies.get(replies.size() - 1), PageCursor.repliesScope(root.getId()))
                    : null;
            items.add(new ThreadListResponse.Item(
                    CommentViews.view(root, parentAuthors, viewerId, stubJobIds),
                    replies.stream().map(r -> CommentViews.view(r, parentAuthors, viewerId, stubJobIds)).toList(),
                    replyCount,
                    nextReplies));
        }
        return new ThreadListResponse(items, nextCursor);
    }

    /** 답글의 직접 부모 작성자. 대부분 이미 읽은 댓글 안에 있고, 없을 때만(부모가 처음 20개 밖) 한 번 더 읽는다. */
    private Map<UUID, Actor> parentAuthors(Map<UUID, Comment> loaded, Map<UUID, List<Comment>> repliesByRoot) {
        Set<UUID> missing = repliesByRoot.values().stream().flatMap(List::stream)
                .map(Comment::getReplyToCommentId)
                .filter(id -> id != null && !loaded.containsKey(id))
                .collect(Collectors.toSet());
        Map<UUID, Actor> authors = new HashMap<>();
        loaded.forEach((id, c) -> authors.put(id, c.getAuthor()));
        if (!missing.isEmpty()) {
            comments.findAllWithAuthorByIdIn(missing).forEach(c -> authors.put(c.getId(), c.getAuthor()));
        }
        return authors;
    }

    private static String cursorOf(Comment last, String scope) {
        return new PageCursor(last.getCreatedAt(), last.getId()).encode(scope);
    }
}
