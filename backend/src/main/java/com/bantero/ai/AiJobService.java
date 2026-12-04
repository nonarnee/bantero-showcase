package com.bantero.ai;

import com.bantero.actor.Actor;
import com.bantero.comment.Comment;
import com.bantero.comment.CommentRepository;
import com.bantero.post.PostRepository;
import com.bantero.thread.CommentViews;
import com.bantero.thread.ThreadListResponse;
import com.bantero.web.ApiException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 작업 조회(PR ③-b, 읽기 전용). 작업 소유자는 트리거 댓글의 작성자다: 소유권 조건은 항상 SQL 에 들어가므로 남의 작업은 존재하지 않는 작업과 구분되지 않는다.
 * 사용자가 없으면(실제 인증 전의 비로컬) 단건은 404, 목록은 빈 목록이다. 인증이 생기면 401 정책을 다시 검토한다.
 */
@Service
public class AiJobService {

    private static final Logger log = LoggerFactory.getLogger(AiJobService.class);

    /** 목록 상한. 진행 중 작업이 이보다 많으면 오래된 작업은 목록에 나오지 않는다(단건 조회로는 볼 수 있다). */
    public static final int LIST_LIMIT = 50;

    private final AiReplyJobRepository jobs;
    private final CommentRepository comments;
    private final PostRepository posts;

    public AiJobService(AiReplyJobRepository jobs, CommentRepository comments, PostRepository posts) {
        this.jobs = jobs;
        this.comments = comments;
        this.posts = posts;
    }

    @Transactional(readOnly = true)
    public AiJobView get(UUID jobId, Optional<UUID> viewerId) {
        // 사용자 없음·없는 작업·남의 작업은 같은 예외를 던진다(존재 여부를 알리지 않는다).
        UUID viewer = viewerId.orElseThrow(AiJobService::notFound);
        AiReplyJobRepository.JobDetail row = jobs.findOwnedJob(jobId, viewer).orElseThrow(AiJobService::notFound);
        return toViews(List.of(row), viewer).get(0);
    }

    @Transactional(readOnly = true)
    public AiJobView.ListResponse listActive(UUID postId, Optional<UUID> viewerId) {
        if (!posts.existsById(postId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "POST_NOT_FOUND", "게시글을 찾을 수 없어요.");
        }
        if (viewerId.isEmpty()) {
            return new AiJobView.ListResponse(List.of());
        }
        List<AiReplyJobRepository.JobDetail> rows = jobs.findActiveOwnedJobs(postId, viewerId.get(), LIST_LIMIT);
        return new AiJobView.ListResponse(toViews(rows, viewerId.get()));
    }

    private List<AiJobView> toViews(List<AiReplyJobRepository.JobDetail> rows, UUID viewer) {
        Map<UUID, ThreadListResponse.CommentView> results = resultComments(rows, viewer);
        return rows.stream().map(row -> {
            ThreadListResponse.CommentView result = null;
            if (AiReplyView.SUCCEEDED.equals(row.status())) {
                result = results.get(row.id());
                if (result == null) {
                    // 완료는 작업 UPDATE 와 AI 댓글 INSERT 가 한 트랜잭션이라 SUCCEEDED 인데 댓글이 없으면 정합성 결함이다. 정상 응답으로 숨기지 않는다.
                    log.error("SUCCEEDED 작업에 결과 댓글이 없어요(정합성 오류). jobId={} status={}", row.id(), row.status());
                    throw new IllegalStateException("SUCCEEDED 작업의 결과 댓글이 없어요.");
                }
            }
            // 등록 응답·멱등 재생과 같은 공개 매핑(AiReplyView.of): FAILED 에서만 코드를 내고 내부 코드는 GENERATION_FAILED/BUDGET_LIMIT 로 바꾼다.
            String failureCode = AiReplyView.of(new AiReplyJobRepository.JobRow(row.id(), row.status(), row.failureCode())).reason();
            return new AiJobView(row.id(), row.triggerCommentId(), row.status(), result, failureCode);
        }).toList();
    }

    /** SUCCEEDED 작업의 jobId → 결과 댓글 뷰. 결과 댓글과 부모(트리거) 작성자를 각각 한 번의 쿼리로 읽는다. */
    private Map<UUID, ThreadListResponse.CommentView> resultComments(List<AiReplyJobRepository.JobDetail> rows, UUID viewer) {
        Set<UUID> ids = new HashSet<>();
        rows.stream().filter(r -> AiReplyView.SUCCEEDED.equals(r.status()) && r.resultCommentId() != null).forEach(r -> ids.add(r.resultCommentId()));
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Comment> found = comments.findAllWithAuthorByIdIn(ids);
        Map<UUID, Comment> byId = new HashMap<>();
        found.forEach(c -> byId.put(c.getId(), c));
        Set<UUID> parentIds = new HashSet<>();
        found.stream().map(Comment::getReplyToCommentId).filter(p -> p != null).forEach(parentIds::add);
        Map<UUID, Actor> parentAuthors = new HashMap<>();
        if (!parentIds.isEmpty()) {
            comments.findAllWithAuthorByIdIn(parentIds).forEach(p -> parentAuthors.put(p.getId(), p.getAuthor()));
        }
        Set<UUID> stubJobIds = CommentViews.stubJobIds(jobs, found);
        Map<UUID, ThreadListResponse.CommentView> out = new HashMap<>();
        for (AiReplyJobRepository.JobDetail r : rows) {
            Comment c = r.resultCommentId() == null ? null : byId.get(r.resultCommentId());
            if (c != null) {
                out.put(r.id(), CommentViews.view(c, parentAuthors, Optional.of(viewer), stubJobIds));
            }
        }
        return out;
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "작업을 찾을 수 없어요.");
    }
}
