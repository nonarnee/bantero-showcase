package com.bantero.ai;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 워커의 네이티브 SQL(계약 §3.1.3, §3.1.4, §4.1). 락 순서(ADR 0008)를 문장 순서로 고정하기 위해 JPA 엔티티 UPDATE 를 쓰지 않는다.
 * claim: 작업 {@code FOR NO KEY UPDATE SKIP LOCKED} → 트리거 읽기(락 없음) → 예산 → 작업 UPDATE.
 * 완료: 트리거 {@code FOR SHARE} → 작업 fencing UPDATE → AI 댓글 INSERT. RUNNING 에서 나가는 모든 UPDATE 는 {@code status='RUNNING' and attempt_count=:n} 이다.
 * 모든 시각은 호출자가 {@code Clock} 에서 한 번 계산해 넘긴다. 여기 SQL 은 구현 PR 의 시험 전까지 {@code [미검증]} 이다.
 */
@Repository
public class AiWorkerRepository {

    public record JobRow(UUID id, String status, int attemptCount, int claimFailureCount, UUID triggerCommentId, UUID agentId, LocalDate reservedBudgetDate) {
        /** PICK 시점의 세대 값(실패 기록 트랜잭션의 비교 기준). */
        public ClaimSeen seen() {
            return new ClaimSeen(status, attemptCount, claimFailureCount, reservedBudgetDate);
        }
    }

    /** 실패 기록 트랜잭션이 행 락을 잡고 읽은 현재 값(F4 2단계 R1). */
    public record LockedJob(String status, int attemptCount, int claimFailureCount, LocalDate reservedBudgetDate) {}

    /** 완료 0행 뒤 진단용 스냅샷(락 없음, 한 문장). */
    public record JobSnapshot(String status, int attemptCount, String failureCode, boolean hasResultComment) {}

    public record ContextRow(UUID id, String authorKind, String body) {}

    /**
     * 트리거·직접 부모·게시글을 한 문장으로 읽은 결과(락 없음). 부모·게시글 칼럼은 행이 없으면 null 이다.
     * {@code parentId} 는 트리거가 가리키는 부모 id 이고 부모 행이 없거나 ACTIVE 가 아니면 호출 가능하지 않다.
     */
    public record TargetRow(String triggerStatus, String triggerAuthorKind, String triggerBody, UUID parentId, String parentStatus,
                            String parentAuthorKind, String parentBody, String postTitle, String postBody) {
        public boolean triggerActive() {
            return "ACTIVE".equals(triggerStatus);
        }

        /** 트리거가 ACTIVE 일 때 호출에 필요한 입력(본문 있는 ACTIVE 부모, 제목·본문 있는 게시글)이 모두 있는가. */
        public boolean inputsValid() {
            return triggerBody != null && parentId != null && "ACTIVE".equals(parentStatus) && parentBody != null && postTitle != null && postBody != null;
        }

        @Override
        public String toString() {
            return "TargetRow[triggerStatus=" + triggerStatus + ", parentStatus=" + parentStatus + "]";
        }
    }

    private final JdbcClient jdbc;

    public AiWorkerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void setStatementTimeoutMs(long ms) {
        jdbc.sql("select set_config('statement_timeout', :v, true)").param("v", ms + "ms").query().singleValue();
    }

    public void setLockTimeoutMs(long ms) {
        jdbc.sql("select set_config('lock_timeout', :v, true)").param("v", ms + "ms").query().singleValue();
    }

    // ---- claim ----

    private static final String PICK_COLUMNS = "select id, status, attempt_count, claim_failure_count, trigger_comment_id, agent_id, reserved_budget_date from ai_reply_jobs ";

    /** lease 가 만료된 RUNNING 작업 하나. {@code ix_ai_reply_jobs_claim_running} 을 쓰는 질의(QUEUED 질의와 분리, CEO 2026-10-31). */
    public Optional<JobRow> pickExpiredRunning(OffsetDateTime now) {
        return jdbc.sql(PICK_COLUMNS + "where status = 'RUNNING' and lease_until < :now order by lease_until for no key update skip locked limit 1")
                .param("now", now).query(this::row).optional();
    }

    /** 시도 한도에 도달한 행도 제외하지 않고 고른다(단순 제외 금지, CEO 2026-10-31). 정리는 claim 이 한다. */
    public Optional<JobRow> pickQueued(OffsetDateTime now) {
        return jdbc.sql(PICK_COLUMNS + "where status = 'QUEUED' and next_attempt_at <= :now order by next_attempt_at for no key update skip locked limit 1")
                .param("now", now).query(this::row).optional();
    }

    /** PICK 행의 id 는 읽었지만 나머지 컬럼 매핑이 실패했다(F4 MAP 단계). id 만 들고 있고 원 예외는 cause 로 보존한다. */
    public static final class RowMappingException extends RuntimeException {
        private final UUID jobId;

        private final ClaimSeen seen;

        RowMappingException(UUID jobId, ClaimSeen seen, Throwable cause) {
            super("job row mapping failed", cause);
            this.jobId = jobId;
            this.seen = seen;
        }

        public UUID jobId() {
            return jobId;
        }

        /** 세대를 결정하는 네 컬럼(status, attempt_count, claim_failure_count, reserved_budget_date)을 모두 읽은 경우에만 값이 있다. */
        public ClaimSeen seen() {
            return seen;
        }
    }

    /** 시험이 직접 부른다(실제 DB 로는 컬럼 매핑 실패를 만들기 어렵다). */
    JobRow row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        UUID id = rs.getObject("id", UUID.class); // 이것이 실패하면 jobId 를 모른다: PICK 단계(식별 불가)
        ClaimSeen seen = null;
        try {
            // 세대를 결정하는 네 컬럼을 먼저 읽는다. 나머지 컬럼의 매핑이 실패해도 이 값은 같은 행(락 보유)에서 읽은 것이라 안전한 세대 확인이 된다.
            String status = rs.getString("status");
            int attempt = rs.getInt("attempt_count");
            int claimFailures = rs.getInt("claim_failure_count");
            LocalDate reserved = rs.getObject("reserved_budget_date", LocalDate.class);
            seen = new ClaimSeen(status, attempt, claimFailures, reserved);
            return new JobRow(id, status, attempt, claimFailures,
                    rs.getObject("trigger_comment_id", UUID.class), rs.getObject("agent_id", UUID.class), reserved);
        } catch (java.sql.SQLException | RuntimeException e) {
            throw new RowMappingException(id, seen, e);
        }
    }

    // ---- 실패 기록(F4 2단계, 계약 설계 §5) ----

    /** R1: 행 락(FOR NO KEY UPDATE)을 잡고 현재 세대 값을 읽는다. 락 대기 시간 초과는 lock_timeout 설정에 따라 55P03 으로 실패한다. 행이 없으면 빈 값. */
    public Optional<LockedJob> lockForFailureRecord(UUID id) {
        return jdbc.sql("select status, attempt_count, claim_failure_count, reserved_budget_date from ai_reply_jobs where id = :id for no key update")
                .param("id", id)
                .query((rs, n) -> new LockedJob(rs.getString("status"), rs.getInt("attempt_count"), rs.getInt("claim_failure_count"),
                        rs.getObject("reserved_budget_date", LocalDate.class)))
                .optional();
    }

    /**
     * R2: 락을 쥔 같은 트랜잭션에서 count+1 과 재선택 시각만 바꾼다(QUEUED 는 next_attempt_at, RUNNING 은 lease_until, 더 긴 대기를 단축하지 않도록 greatest).
     * status·attempt_count·예약 날짜·failure_code 는 건드리지 않아 모든 CHECK 를 그대로 통과한다. 락 아래에서 0행이면 불변식 위반이다.
     * 갱신 뒤 claim_failure_count 를 돌려준다(0행이면 빈 값).
     */
    public Optional<Integer> recordClaimFailure(UUID id, String seenStatus, int seenAttempt, int seenCount, OffsetDateTime until, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs set
                       claim_failure_count = claim_failure_count + 1,
                       next_attempt_at = case when status = 'QUEUED' then greatest(next_attempt_at, :until) else next_attempt_at end,
                       lease_until = case when status = 'RUNNING' then greatest(lease_until, :until) else lease_until end,
                       updated_at = :now
                 where id = :id and status = :status and attempt_count = :attempt and claim_failure_count = :count
                returning claim_failure_count
                """).param("id", id).param("status", seenStatus).param("attempt", seenAttempt).param("count", seenCount)
                .param("until", until).param("now", now)
                .query(Integer.class).optional();
    }

    /**
     * B 보류(F4 3a, 설계 §8·§13 #4): 락을 쥔 같은 트랜잭션에서 <b>가시 시각만</b> 미룬다(QUEUED 는 next_attempt_at, RUNNING 은 lease_until, 더 긴 대기를 단축하지 않도록 greatest).
     * status·attempt_count·claim_failure_count·예약 날짜·failure_code·예산은 건드리지 않아 모든 CHECK 를 그대로 통과한다. 세대 fencing 은 status·attempt·count 다.
     * 락 아래에서 0행이면 불변식 위반이다. 영향 행 수를 돌려준다.
     */
    public int holdVisibleTime(UUID id, String seenStatus, int seenAttempt, int seenCount, OffsetDateTime until, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs set
                       next_attempt_at = case when status = 'QUEUED' then greatest(next_attempt_at, :until) else next_attempt_at end,
                       lease_until = case when status = 'RUNNING' then greatest(lease_until, :until) else lease_until end,
                       updated_at = :now
                 where id = :id and status = :status and attempt_count = :attempt and claim_failure_count = :count
                """).param("id", id).param("status", seenStatus).param("attempt", seenAttempt).param("count", seenCount)
                .param("until", until).param("now", now).update();
    }

    /** half-open 연결 점검: 문장 타임아웃 2초(호출자가 읽기 전용 트랜잭션 안에서 부른다). */
    public void ping() {
        jdbc.sql("select set_config('statement_timeout', '2000ms', true)").query().singleValue();
        jdbc.sql("select 1").query().singleValue();
    }

    /** 락 없는 트리거 상태 읽기(조기 취소). 행이 없으면 불변식 위반이다. */
    public Optional<String> triggerStatus(UUID commentId) {
        return jdbc.sql("select status from comments where id = :id").param("id", commentId).query(String.class).optional();
    }

    /** B1 정리: QUEUED 이고 시도 한도에 도달한 작업을 FAILED(ATTEMPTS_EXHAUSTED)로. 예산은 건드리지 않는다. */
    public int cleanExhausted(UUID id, int max, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs set status = 'FAILED', failure_code = 'ATTEMPTS_EXHAUSTED', lease_until = null, updated_at = :now
                 where id = :id and status = 'QUEUED' and attempt_count >= :max
                """).param("id", id).param("max", max).param("now", now).update();
    }

    /** claim 단계 취소·실패 전이. 호출자는 이미 작업 행 락을 쥐고 있다. */
    public int closeClaimed(UUID id, String seenStatus, int seenAttempt, String status, String failureCode, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs set status = :status, failure_code = :code, lease_until = null, reserved_budget_date = null, updated_at = :now
                 where id = :id and status = :seen and attempt_count = :a
                """).param("id", id).param("seen", seenStatus).param("a", seenAttempt)
                .param("status", status).param("code", failureCode).param("now", now).update();
    }

    /** claim 성공: RUNNING, attempt+1, lease, 예약 날짜 NULL, claim 실패 횟수 리셋(F4 CEO 승인 §13 #1). */
    public int startRunning(UUID id, String seenStatus, int seenAttempt, OffsetDateTime leaseUntil, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs set status = 'RUNNING', attempt_count = attempt_count + 1, lease_until = :lease,
                       reserved_budget_date = null, claim_failure_count = 0, updated_at = :now
                 where id = :id and status = :seen and attempt_count = :a
                """).param("id", id).param("seen", seenStatus).param("a", seenAttempt)
                .param("lease", leaseUntil).param("now", now).update();
    }

    /**
     * claim 실패 3회째 종결(F4 3b, 설계 §14·정산표 #28·#29). 호출자는 이미 작업 행 락(R1)을 쥐고 있다. FAILED(CLAIM_FAILED), count+1, lease·예약 NULL.
     * 예약 해제((c))는 이 문장이 아니라 호출자가 같은 트랜잭션에서 작업이 쥔 날짜로 한다. seen 세대 조건이 걸려 있어 낡은 세대에는 0행이다.
     */
    public int terminateClaimFailed(UUID id, String seenStatus, int seenAttempt, int seenCount, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs set claim_failure_count = claim_failure_count + 1, status = 'FAILED', failure_code = 'CLAIM_FAILED',
                       lease_until = null, reserved_budget_date = null, updated_at = :now
                 where id = :id and status = :status and attempt_count = :attempt and claim_failure_count = :count
                """).param("id", id).param("status", seenStatus).param("attempt", seenAttempt).param("count", seenCount).param("now", now).update();
    }

    // ---- 예산 (계약 §3.1.3 (b)(c)(d)) ----

    /** (b) 예약 → 소비. 반드시 1행. */
    public int budgetConsumeReserved(LocalDate d) {
        return jdbc.sql("update ai_daily_budgets set reserved_calls = reserved_calls - 1, consumed_calls = consumed_calls + 1 where budget_date_utc = :d and reserved_calls > 0")
                .param("d", d).update();
    }

    /** (c) 해제. 반드시 1행. */
    public int budgetRelease(LocalDate d) {
        return jdbc.sql("update ai_daily_budgets set reserved_calls = reserved_calls - 1 where budget_date_utc = :d and reserved_calls > 0")
                .param("d", d).update();
    }

    /** (d) 예약 없이 소비 한 칸(재시도·복구·날짜 이동). 0행이면 한도 도달. */
    public int budgetConsumeNew(LocalDate e, int limit) {
        return jdbc.sql("""
                insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls)
                select :e, 0, 1, :limit where :limit > 0
                on conflict (budget_date_utc) do update
                   set consumed_calls = ai_daily_budgets.consumed_calls + 1
                 where ai_daily_budgets.reserved_calls + ai_daily_budgets.consumed_calls < ai_daily_budgets.limit_calls
                """).param("e", e).param("limit", limit).update();
    }

    // ---- 컨텍스트 ----

    /** 호출 대상(트리거·부모·게시글)을 락 없이 한 문장으로 읽는다. 트리거 행 자체가 없으면 empty(불변식 위반)다. */
    public Optional<TargetRow> readTarget(UUID triggerId) {
        return jdbc.sql("""
                select c.status as t_status, ca.kind as t_kind, c.body as t_body, c.reply_to_comment_id as parent_id,
                       par.status as p_status, pa.kind as p_kind, par.body as p_body, p.title as post_title, p.body as post_body
                  from comments c
                  join actors ca on ca.id = c.author_id
                  left join posts p on p.id = c.post_id
                  left join comments par on par.id = c.reply_to_comment_id
                  left join actors pa on pa.id = par.author_id
                 where c.id = :t
                """).param("t", triggerId)
                .query((rs, n) -> new TargetRow(rs.getString("t_status"), rs.getString("t_kind"), rs.getString("t_body"), rs.getObject("parent_id", UUID.class),
                        rs.getString("p_status"), rs.getString("p_kind"), rs.getString("p_body"), rs.getString("post_title"), rs.getString("post_body")))
                .optional();
    }

    /** 같은 스레드의 ACTIVE 댓글 중 트리거 시각까지 최근 {@code limit} 개(오래된 것부터). 삭제된 댓글 본문은 읽지 않는다(계약 §6). */
    public List<ContextRow> readContext(UUID triggerId, int limit) {
        List<ContextRow> newestFirst = jdbc.sql("""
                select c.id, a.kind, c.body from comments c join actors a on a.id = c.author_id,
                       (select coalesce(root_comment_id, id) as root, created_at from comments where id = :t) t
                 where c.status = 'ACTIVE' and (c.id = t.root or c.root_comment_id = t.root) and c.created_at <= t.created_at
                 order by c.created_at desc, c.id desc limit :limit
                """).param("t", triggerId).param("limit", limit)
                .query((rs, n) -> new ContextRow(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("body"))).list();
        return newestFirst.reversed();
    }

    // ---- 완료 ----

    public Optional<String> lockTriggerShare(UUID commentId) {
        return jdbc.sql("select status from comments where id = :id for share").param("id", commentId).query(String.class).optional();
    }

    /** Reply 성공 전이(fencing). 메타데이터는 성공한 완료에서만 기록한다(CEO 2026-11-01). */
    public int completeSucceeded(UUID id, int attempt, String modelId, String promptVersion, List<UUID> contextIds, OffsetDateTime now) {
        String ctx = contextIds.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        return jdbc.sql("""
                update ai_reply_jobs set status = 'SUCCEEDED', lease_until = null, model_id = :model, prompt_version = :pv,
                       context_comment_ids = cast(:ctx as uuid[]), updated_at = :now
                 where id = :id and status = 'RUNNING' and attempt_count = :a
                """).param("id", id).param("a", attempt).param("model", modelId).param("pv", promptVersion)
                .param("ctx", ctx).param("now", now).update();
    }

    /** fencing 종료 전이: SKIPPED/CANCELLED(code null) 또는 FAILED(code). */
    public int finishRunning(UUID id, int attempt, String status, String failureCode, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs set status = :status, failure_code = :code, lease_until = null, updated_at = :now
                 where id = :id and status = 'RUNNING' and attempt_count = :a
                """).param("id", id).param("a", attempt).param("status", status).param("code", failureCode).param("now", now).update();
    }

    /** Transient: 한 문장에서 MAX 를 판정한다(행 락 아래의 attempt_count 기준). QUEUED 복귀 분기에서만 claim_failure_count 를 0 으로 되돌린다(F4 3b). 반환은 새 상태, 0행이면 empty. */
    public Optional<String> transientFailure(UUID id, int attempt, int max, OffsetDateTime retryAt, OffsetDateTime now) {
        return jdbc.sql("""
                update ai_reply_jobs
                   set status          = case when attempt_count < :max then 'QUEUED' else 'FAILED' end,
                       failure_code    = case when attempt_count < :max then null else 'TRANSIENT_ERROR' end,
                       next_attempt_at = case when attempt_count < :max then :retryAt else next_attempt_at end,
                       claim_failure_count = case when attempt_count < :max then 0 else claim_failure_count end,
                       lease_until     = null,
                       updated_at      = :now
                 where id = :id and status = 'RUNNING' and attempt_count = :a
                returning status
                """).param("id", id).param("a", attempt).param("max", max).param("retryAt", retryAt).param("now", now)
                .query(String.class).optional();
    }

    /** AI 댓글 INSERT(ADR 0005 규칙: 부모 잠금 뒤 GREATEST 시각). 트리거가 ACTIVE 가 아니면 0행. */
    public int insertAiComment(UUID commentId, UUID jobId, UUID triggerId, UUID agentId, String body) {
        return jdbc.sql("""
                insert into comments (id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at, generated_by_job_id)
                select :id, p.post_id, :agent, coalesce(p.root_comment_id, p.id), p.id, :body, 'ACTIVE',
                       greatest(clock_timestamp(), p.created_at + interval '1 microsecond'), :job
                  from comments p where p.id = :trigger and p.status = 'ACTIVE'
                """).param("id", commentId).param("agent", agentId).param("body", body).param("job", jobId).param("trigger", triggerId).update();
    }

    /** 0행 뒤 진단: 작업 상태와 결과 댓글 존재를 한 스냅샷에서 읽는다(락 없음). */
    public Optional<JobSnapshot> snapshot(UUID jobId) {
        return jdbc.sql("""
                select j.status, j.attempt_count, j.failure_code,
                       exists (select 1 from comments c where c.generated_by_job_id = j.id) as has_result
                  from ai_reply_jobs j where j.id = :id
                """).param("id", jobId)
                .query((rs, n) -> new JobSnapshot(rs.getString("status"), rs.getInt("attempt_count"), rs.getString("failure_code"), rs.getBoolean("has_result")))
                .optional();
    }
}
