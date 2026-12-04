package com.bantero.ai;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * AI 작업·예산의 네이티브 SQL. 락 순서(ADR 0008)를 문장 순서로 고정하기 위해 JPA 엔티티 UPDATE 를 쓰지 않는다.
 * 등록 트랜잭션에서의 순서: 키 → 부모 FOR SHARE → 댓글 INSERT → {@link #reserveBudget} → {@link #insertQueued}.
 */
@Repository
public class AiReplyJobRepository {

    public record JobRow(UUID id, String status, String failureCode) {}

    /** 조회 API 용 작업 행. {@code resultCommentId} 는 {@code comments.generated_by_job_id} 로 연결된 댓글(없으면 null). */
    public record JobDetail(UUID id, UUID triggerCommentId, String status, String failureCode, UUID resultCommentId) {}

    /** 트리거 판정에 쓰는 부모 작성자. 락 없이 읽는다(lockParent 에 조인하지 않는다). */
    public record CommentAuthor(UUID authorId, String kind, String seedKey) {}

    private final JdbcClient jdbc;

    public AiReplyJobRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 부모 댓글 작성자를 락 없이 읽는다. 호출 전에 부모 행은 이미 FOR SHARE 로 잠겨 있어 author_id 는 같은 트랜잭션 동안 바뀌지 않는다. */
    public Optional<CommentAuthor> findCommentAuthor(UUID commentId) {
        return jdbc.sql("select a.id, a.kind, a.seed_key from comments c join actors a on a.id = c.author_id where c.id = :id")
                .param("id", commentId)
                .query((rs, n) -> new CommentAuthor(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("seed_key")))
                .optional();
    }

    /** 계약 §3.1.3 (a). 영향 행 1 이면 예약 성공, 0 이면 한도 도달. limit_calls 는 행이 처음 만들어질 때의 값으로 고정된다. */
    public int reserveBudget(LocalDate budgetDateUtc, int limit) {
        return jdbc.sql("""
                insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
                select :d, 1, 0, :limit where :limit > 0
                on conflict (budget_date_utc) do update
                   set reserved_calls = ai_daily_budgets.reserved_calls + 1
                 where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls
                """)
                .param("d", budgetDateUtc).param("limit", limit).update();
    }

    public int insertQueued(UUID jobId, UUID agentId, UUID triggerCommentId, LocalDate reservedDate, OffsetDateTime now) {
        return jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :trigger, 'QUEUED', 0, :now, :reserved, :now, :now)
                """)
                .param("id", jobId).param("agent", agentId).param("trigger", triggerCommentId)
                .param("reserved", reservedDate).param("now", now).update();
    }

    /** 멱등 재생용: 트리거 댓글에 연결된 작업의 현재 상태. unique(trigger_comment_id, agent_id) 의 선행 컬럼을 쓴다. */
    public Optional<JobRow> findByTrigger(UUID triggerCommentId) {
        return jdbc.sql("select id, status, failure_code from ai_reply_jobs where trigger_comment_id = :t order by created_at, id limit 1")
                .param("t", triggerCommentId)
                .query((rs, n) -> new JobRow(rs.getObject("id", UUID.class), rs.getString("status"), rs.getString("failure_code")))
                .optional();
    }

    /** Comment.generation 배치 조회: 주어진 작업 id 중 model_id 가 stub 접두어로 시작하는 것(한 번의 쿼리). */
    public Set<UUID> findStubJobIds(Collection<UUID> jobIds) {
        if (jobIds.isEmpty()) {
            return Set.of();
        }
        List<UUID> ids = List.copyOf(jobIds);
        return jdbc.sql("select id from ai_reply_jobs where id in (:ids) and starts_with(model_id, :prefix)")
                .param("ids", ids).param("prefix", ModelIds.STUB_PREFIX)
                .query(UUID.class).list().stream().collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 단건 조회. 소유권(트리거 댓글의 작성자 = 요청자)을 SQL 조건으로 건다. 작업과 결과 댓글 id 를 한 문장으로 읽어 같은 스냅샷에서 만든다.
     */
    public Optional<JobDetail> findOwnedJob(UUID jobId, UUID ownerId) {
        return jdbc.sql("""
                select j.id, j.trigger_comment_id, j.status, j.failure_code, r.id as result_comment_id
                from ai_reply_jobs j
                join comments t on t.id = j.trigger_comment_id
                left join comments r on r.generated_by_job_id = j.id
                where j.id = :id and t.author_id = :owner
                """)
                .param("id", jobId).param("owner", ownerId)
                .query(AiReplyJobRepository::detail).optional();
    }

    /** 진행 중(QUEUED·RUNNING) 작업 목록. 소유권·게시글 조건을 SQL 에 걸고 최근 생성 순(created_at DESC, id DESC)으로 limit 개까지. 진행 중이면 결과 댓글이 없다. */
    public List<JobDetail> findActiveOwnedJobs(UUID postId, UUID ownerId, int limit) {
        return jdbc.sql("""
                select j.id, j.trigger_comment_id, j.status, j.failure_code, null::uuid as result_comment_id
                from ai_reply_jobs j
                join comments t on t.id = j.trigger_comment_id
                where t.post_id = :post and t.author_id = :owner and j.status in ('QUEUED', 'RUNNING')
                order by j.created_at desc, j.id desc
                limit :limit
                """)
                .param("post", postId).param("owner", ownerId).param("limit", limit)
                .query(AiReplyJobRepository::detail).list();
    }

    private static JobDetail detail(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new JobDetail(rs.getObject("id", UUID.class), rs.getObject("trigger_comment_id", UUID.class),
                rs.getString("status"), rs.getString("failure_code"), rs.getObject("result_comment_id", UUID.class));
    }
}
