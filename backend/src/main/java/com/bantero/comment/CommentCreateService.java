package com.bantero.comment;

import com.bantero.actor.Actor;
import com.bantero.actor.ActorKind;
import com.bantero.actor.ActorRepository;
import com.bantero.ai.AiReplyJobRepository;
import com.bantero.ai.AiReplyView;
import com.bantero.ai.AiSettings;
import com.bantero.idempotency.IdempotencyRequestRepository;
import com.bantero.idempotency.RequestHash;
import com.bantero.post.PostRepository;
import com.bantero.thread.CommentViews;
import com.bantero.thread.ThreadListResponse;
import com.bantero.web.ApiException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 댓글 등록(계약 §3.5, §4). 한 트랜잭션에서 아래 순서로 처리한다. 실패(404·409)는 예외로 롤백되어 키를 소비하지 않는다.
 * <ol>
 *   <li>작성자 확인: 개발 사용자 actor 가 없거나 HUMAN 이 아니면 401(CEO 2026-10-30)</li>
 *   <li>게시글 확인(404). 락이 없으므로 락 순서에 영향이 없다</li>
 *   <li>키 선점 {@code INSERT … ON CONFLICT DO NOTHING}: 0행이면 해시를 비교해 같으면 <b>재검증 없이</b> 현재 상태를 돌려주고(200), 다르면 409</li>
 *   <li>답글이면 부모 {@code FOR SHARE}(없음·다른 게시글 404, 삭제됨 409) 후 {@code INSERT … SELECT GREATEST(…)}</li>
 *   <li>(3단계) 트리거면 같은 트랜잭션에서 예산 예약 → 작업 INSERT. 한도에 도달하면 댓글만 저장하고 NOT_SCHEDULED. 작업 INSERT 가 실패하면 댓글·예약·키가 모두 롤백된다</li>
 *   <li>응답은 항상 DB 에서 다시 읽어 만든다(201 과 200 의 {@code createdAt} 이 같은 저장값이 되게)</li>
 * </ol>
 * 락 순서는 키 행 → 부모 행 → (새 행 INSERT) → 예산 행 → 작업 INSERT 한 방향뿐이다(ADR 0008, 계약 §3.1.7). 본문은 {@link NormalizedBody}만 받는다.
 */
@Service
public class CommentCreateService {

    private static final Logger log = LoggerFactory.getLogger(CommentCreateService.class);

    public record Result(ThreadListResponse.CommentView comment, boolean created, AiReplyView aiReply) {}

    private final ActorRepository actors;
    private final PostRepository posts;
    private final CommentRepository comments;
    private final IdempotencyRequestRepository idempotency;
    private final AiReplyJobRepository aiJobs;
    private final AiSettings ai;
    private final Clock clock;

    public CommentCreateService(ActorRepository actors, PostRepository posts, CommentRepository comments,
                                IdempotencyRequestRepository idempotency, AiReplyJobRepository aiJobs, AiSettings ai, Clock clock) {
        this.actors = actors;
        this.posts = posts;
        this.comments = comments;
        this.idempotency = idempotency;
        this.aiJobs = aiJobs;
        this.ai = ai;
        this.clock = clock;
    }

    @Transactional
    public Result create(UUID actorId, UUID postId, UUID key, NormalizedBody body, UUID replyToCommentId) {
        requireHumanActor(actorId);
        if (!posts.existsById(postId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "POST_NOT_FOUND", "게시글을 찾을 수 없어요.");
        }

        UUID commentId = UUID.randomUUID();
        byte[] hash = RequestHash.ofComment(postId, body, replyToCommentId);
        if (idempotency.claim(actorId, key, hash, commentId) == 0) {
            var claimed = idempotency.findClaimed(actorId, key)
                    .orElseThrow(() -> new IllegalStateException("선점 충돌 뒤 키 행을 읽지 못했어요."));
            if (!MessageDigest.isEqual(claimed.getRequestHash(), hash)) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "같은 키로 다른 요청을 보낼 수 없어요.");
            }
            // 재생(D6): 작업·예약을 만들지 않고 연결된 작업의 현재 상태만 읽는다. 없으면 null.
            AiReplyView replayed = aiJobs.findByTrigger(claimed.getCommentId()).map(AiReplyView::of).orElse(null);
            return new Result(render(claimed.getCommentId(), actorId), false, replayed);
        }

        AiReplyView aiReply = null;
        if (replyToCommentId == null) {
            expectOneRow(comments.insertRoot(commentId, postId, actorId, body.value()));
        } else {
            var parent = comments.lockParent(replyToCommentId, postId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "REPLY_TARGET_NOT_FOUND", "답글을 달 댓글을 찾을 수 없어요."));
            if (!"ACTIVE".equals(parent.getStatus())) {
                throw new ApiException(HttpStatus.CONFLICT, "REPLY_TARGET_DELETED", "삭제된 댓글에는 답글을 달 수 없어요.");
            }
            expectOneRow(comments.insertReply(commentId, postId, actorId, replyToCommentId, body.value()));
            aiReply = scheduleAiReply(commentId, replyToCommentId);
        }
        return new Result(render(commentId, actorId), true, aiReply);
    }

    /**
     * D2 트리거 판정과 작업 생성. mode=off 이거나 부모 작성자가 허용 목록의 AI 가 아니면 null(트리거 아님).
     * 부모는 이미 FOR SHARE 로 잠겨 있어 부모의 author_id 는 이 트랜잭션 동안 바뀌지 않는다. actors.seed_key 는 잠그지 않으며 앱 코드에 갱신 경로가 없다.
     * 작업 시각과 UTC 예산 날짜는 같은 Clock 순간에서 함께 계산한다(R3.1). 예약이 성공한 뒤 작업 INSERT 가 실패하면 예외로 전체가 롤백된다.
     */
    private AiReplyView scheduleAiReply(UUID triggerCommentId, UUID parentId) {
        if (!ai.scheduling()) {
            return null;
        }
        var agent = aiJobs.findCommentAuthor(parentId).orElse(null);
        if (agent == null || !"AI".equals(agent.kind()) || agent.seedKey() == null || !ai.triggerSeedKeys().contains(agent.seedKey())) {
            return null;
        }
        Instant now = clock.instant();
        LocalDate budgetDate = LocalDate.ofInstant(now, ZoneOffset.UTC);
        if (aiJobs.reserveBudget(budgetDate, ai.dailyLimit()) == 0) {
            return AiReplyView.notScheduledBudgetLimit();
        }
        UUID jobId = UUID.randomUUID();
        expectOneRow(aiJobs.insertQueued(jobId, agent.authorId(), triggerCommentId, budgetDate, OffsetDateTime.ofInstant(now, ZoneOffset.UTC)));
        return AiReplyView.queued(jobId);
    }

    private void requireHumanActor(UUID actorId) {
        Optional<Actor> actor = actors.findById(actorId);
        if (actor.isEmpty() || actor.get().getKind() != ActorKind.HUMAN) {
            // 사용자 ID 는 로그에 남기지 않는다.
            log.warn("쓰기 요청의 작성자 actor 가 DB 에 없거나 HUMAN 이 아니에요(시드 또는 bantero.dev-user.id 확인).");
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "로그인이 필요해요.");
        }
    }

    /** 부모를 이미 잠갔으므로 0행은 일어나면 안 된다. 원인을 추정해 응답하지 않고 내부 오류로 롤백한다. */
    private static void expectOneRow(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("댓글 삽입이 1행이 아니에요: " + rows);
        }
    }

    private ThreadListResponse.CommentView render(UUID commentId, UUID viewerId) {
        Comment c = comments.findAllWithAuthorByIdIn(List.of(commentId)).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("저장한 댓글을 다시 읽지 못했어요."));
        Map<UUID, Actor> parentAuthors = new HashMap<>();
        if (c.getReplyToCommentId() != null) {
            comments.findAllWithAuthorByIdIn(List.of(c.getReplyToCommentId()))
                    .forEach(p -> parentAuthors.put(p.getId(), p.getAuthor()));
        }
        return CommentViews.view(c, parentAuthors, Optional.of(viewerId), CommentViews.stubJobIds(aiJobs, List.of(c)));
    }
}
