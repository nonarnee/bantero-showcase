package com.bantero.post;

import com.bantero.actor.Actor;
import com.bantero.actor.ActorKind;
import com.bantero.comment.CommentRepository;
import com.bantero.comment.KindCount;
import com.bantero.web.ApiException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PostService {

    private final PostRepository posts;
    private final CommentRepository comments;

    public PostService(PostRepository posts, CommentRepository comments) {
        this.posts = posts;
        this.comments = comments;
    }

    /** 세 조회는 한 읽기 전용 트랜잭션이지만 READ COMMITTED 라 같은 스냅샷은 아니다(계약: 목록과의 읽기 시점 차이는 정상). */
    @Transactional(readOnly = true)
    public PostResponse get(UUID postId) {
        Post post = posts.findWithAuthorById(postId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "POST_NOT_FOUND", "게시글을 찾을 수 없어요."));
        List<KindCount> active = comments.countActiveByAuthorKind(postId);
        List<KindCount> roots = comments.countRootsByAuthorKind(postId);

        long human = of(active, ActorKind.HUMAN);
        long ai = of(active, ActorKind.AI);
        long rootHuman = of(roots, ActorKind.HUMAN);
        long rootAi = of(roots, ActorKind.AI);

        Actor author = post.getAuthor();
        return new PostResponse(
                post.getId(), post.getTitle(), post.getCategory(), post.getBody(), post.isSample(),
                new PostResponse.Author(author.getId(), author.getDisplayName(), author.getKind().name(), author.getAvatarUrl()),
                null, // source: 2단계에서는 항상 null. 외부 출처 구조(유튜브 등)는 후속 단계에서 정한다.
                post.getCreatedAt(),
                new PostResponse.CommentCounts(human, ai, human + ai),
                new PostResponse.ThreadCounts(rootHuman + rootAi, rootHuman, rootAi));
    }

    private static long of(List<KindCount> rows, ActorKind kind) {
        return rows.stream().filter(r -> r.kind() == kind).mapToLong(KindCount::count).sum();
    }
}
