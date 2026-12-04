package com.bantero.stage3;

import static com.bantero.support.ConstraintAssertions.CHECK_VIOLATION;
import static com.bantero.support.ConstraintAssertions.FOREIGN_KEY_VIOLATION;
import static com.bantero.support.ConstraintAssertions.UNIQUE_VIOLATION;
import static com.bantero.support.ConstraintAssertions.assertAccepted;
import static com.bantero.support.ConstraintAssertions.assertViolation;
import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.bantero.support.Stage3CandidateDatabaseTest;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;

/**
 * RT-39 (후보 스키마 기준 일부) + 계약 §2.1 의 T6-5·T6-6·T6-7(빈 DB 경로). 서비스를 우회한 직접 INSERT 로 후보 제약을 확인한다.
 * 이제 대상은 운영 마이그레이션 V2({@code db/migration/V2__create_stage3_job_budget.sql})다.
 */
class D4SchemaCandidateTest extends Stage3CandidateDatabaseTest {

    private UUID trigger;

    @BeforeEach
    void seed() {
        db.baseline();
        UUID root = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "나사 댓글", "ACTIVE", OffsetDateTime.now().minusMinutes(2), null, null);
        trigger = db.comment(UUID.randomUUID(), POST_1, HUMAN, root, root, "사람 답글", "ACTIVE", OffsetDateTime.now().minusMinutes(1), null, null);
    }

    private void insertJob(UUID id, UUID triggerId, String status, int attempt, boolean lease, String failureCode, LocalDate reserved) {
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, lease_until, next_attempt_at, failure_code, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :trigger, :status, :attempt, :lease, now(), :failure, :reserved, now(), now())
                """)
                .param("id", id).param("agent", AI).param("trigger", triggerId).param("status", status).param("attempt", attempt)
                .param("lease", lease ? OffsetDateTime.now().plusSeconds(90) : null).param("failure", failureCode).param("reserved", reserved).update();
    }

    private UUID newJob() {
        UUID id = UUID.randomUUID();
        insertJob(id, trigger, "QUEUED", 0, false, null, LocalDate.now());
        return id;
    }

    private UUID aiComment(UUID jobId) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at, generated_by_job_id)
                select :id, post_id, :author, root_comment_id, id, 'AI 답글', 'ACTIVE', clock_timestamp(), :job from comments where id = :trigger
                """)
                .param("id", id).param("author", AI).param("job", jobId).param("trigger", trigger).update();
        return id;
    }

    @Test
    @DisplayName("전제: 빈 DB 에서 Flyway 가 V1·V2(·V3) 를 순서대로 적용했고 Hibernate validate 가 통과해 컨텍스트가 떴다(T6-7 빈 DB 경로)")
    void t6_7_emptyDatabasePath() {
        List<String> applied = jdbc.sql("select version || ':' || success from flyway_schema_history where version is not null order by installed_rank")
                .query(String.class).list();
        assertThat(applied).containsExactly("1:true", "2:true", "3:true"); // V3(계정, PR-1(b-2))도 빈 DB 경로에서 함께 적용된다
    }

    @Test
    @DisplayName("T6-5: 같은 generated_by_job_id 로 두 댓글을 넣으면 uq_comments_generated_by_job 이 거절하고, NULL 은 여러 개 허용한다")
    void t6_5_generatedByJobUnique() {
        UUID job = newJob();
        assertAccepted(() -> aiComment(job));
        assertViolation(UNIQUE_VIOLATION, "uq_comments_generated_by_job", () -> aiComment(job));
        Long nulls = jdbc.sql("select count(*) from comments where generated_by_job_id is null").query(Long.class).single();
        assertThat(nulls).as("시험 시작 시 만든 나사 원댓글·사람 답글 2개는 NULL, NULL 은 여러 개 허용").isEqualTo(2);
    }

    @Test
    @DisplayName("T6-5: 존재하지 않는 작업을 가리키면 fk_comments_generated_by_job 이 거절한다")
    void generatedByJobMustReferenceJob() {
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_generated_by_job", () -> aiComment(UUID.randomUUID()));
    }

    @Test
    @DisplayName("T6-6: generated_by_job_id 를 포함하는 유니크 인덱스는 그 컬럼 하나뿐이고, 삭제 UPDATE 가 바꾸는 컬럼(status, body, deleted_at)을 포함한 유니크 인덱스는 없다")
    void t6_6_uniqueIndexColumns() {
        List<String> uniqueIndexes = jdbc.sql("""
                select i.indexrelid::regclass::text || ':' || string_agg(a.attname, ',' order by k.ord)
                from pg_index i
                join pg_class c on c.oid = i.indrelid
                cross join lateral unnest(i.indkey) with ordinality as k(attnum, ord)
                join pg_attribute a on a.attrelid = c.oid and a.attnum = k.attnum
                where c.relname = 'comments' and i.indisunique
                group by i.indexrelid
                order by 1
                """).query(String.class).list();
        assertThat(uniqueIndexes).contains("uq_comments_generated_by_job:generated_by_job_id");
        assertThat(uniqueIndexes.stream().filter(s -> s.contains("generated_by_job_id")).toList())
                .as("generated_by_job_id 를 포함하는 유니크 인덱스").containsExactly("uq_comments_generated_by_job:generated_by_job_id");
        for (String s : uniqueIndexes) {
            String columns = s.substring(s.indexOf(':') + 1);
            assertThat(List.of(columns.split(","))).as("유니크 인덱스 %s", s).doesNotContain("status", "body", "deleted_at");
        }
    }

    @Test
    @DisplayName("순환 FK: 사람 댓글 → 작업 → AI 댓글 순서로 DEFERRABLE 없이 저장되고, FK 는 지연 가능하지 않으며, 역순(AI 댓글이 작업보다 먼저)은 거절된다")
    void insertOrderWithoutDeferrable() {
        List<Boolean> deferrable = jdbc.sql("select condeferrable from pg_constraint where conname in ('fk_comments_generated_by_job', 'fk_ai_reply_jobs_trigger', 'fk_ai_reply_jobs_agent')")
                .query(Boolean.class).list();
        assertThat(deferrable).hasSize(3).containsOnly(false);
        UUID job = newJob();
        assertAccepted(() -> aiComment(job));
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_generated_by_job", () -> aiComment(UUID.randomUUID()));
    }

    @Test
    @DisplayName("TRUNCATE: comments 와 ai_reply_jobs 는 서로 참조하므로 한쪽만 TRUNCATE 하면 거절(0A000), 같은 문장에 넣으면 성공한다")
    void truncateNeedsSameStatement() {
        for (String single : List.of("comments", "ai_reply_jobs")) {
            Throwable thrown = catchThrowable(() -> jdbc.sql("truncate table " + single).update());
            assertThat(thrown).as("TRUNCATE %s 단독", single).isNotNull();
            PSQLException pg = causeOf(thrown);
            assertThat(pg.getSQLState()).as(pg.getMessage()).isEqualTo("0A000");
        }
        assertAccepted(() -> jdbc.sql("truncate table accounts, ai_reply_jobs, ai_daily_budgets, idempotency_requests, comments, posts, actors").update());
    }

    private static PSQLException causeOf(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof PSQLException pg) {
                return pg;
            }
        }
        throw new AssertionError("PostgreSQL 예외가 원인에 없다: " + t);
    }

    @Test
    @DisplayName("후보 작업 CHECK(예약-상태·lease-상태·실패 코드·상태 값·attempt): 유효 조합은 통과, 위반마다 지정한 제약 이름으로 거절")
    void jobStateChecks() {
        LocalDate today = LocalDate.now();
        // 유효: 최초 QUEUED(예약), 재시도 QUEUED(예약 없음), RUNNING(lease), SUCCEEDED/SKIPPED/CANCELLED(무엇도 없음), FAILED(코드)
        record Case(String status, int attempt, boolean lease, String failure, LocalDate reserved, boolean valid, String constraint) {}
        List<Case> cases = List.of(
                new Case("QUEUED", 0, false, null, today, true, null),
                new Case("QUEUED", 1, false, null, null, true, null),
                new Case("RUNNING", 1, true, null, null, true, null),
                new Case("SUCCEEDED", 1, false, null, null, true, null),
                new Case("SKIPPED", 1, false, null, null, true, null),
                new Case("CANCELLED", 0, false, null, null, true, null),
                new Case("FAILED", 2, false, "LEASE_EXPIRED", null, true, null),
                new Case("QUEUED", 0, false, null, null, false, "ck_ai_reply_jobs_reservation"),      // 최초 QUEUED 인데 예약 없음
                new Case("QUEUED", 1, false, null, today, false, "ck_ai_reply_jobs_reservation"),     // 재시도 QUEUED 가 예약을 쥠
                new Case("RUNNING", 1, true, null, today, false, "ck_ai_reply_jobs_reservation"),     // RUNNING 이 예약을 쥠
                new Case("SUCCEEDED", 1, false, null, today, false, "ck_ai_reply_jobs_reservation"),  // 종료 상태가 예약을 쥠
                new Case("RUNNING", 1, false, null, null, false, "ck_ai_reply_jobs_lease"),           // lease 누락
                new Case("SUCCEEDED", 1, true, null, null, false, "ck_ai_reply_jobs_lease"),          // 종료 상태에 lease
                new Case("FAILED", 1, false, null, null, false, "ck_ai_reply_jobs_failure"),          // 실패 코드 없는 FAILED
                new Case("SUCCEEDED", 1, false, "X", null, false, "ck_ai_reply_jobs_failure"),        // 성공인데 실패 코드
                new Case("DONE", 1, false, null, null, false, "ck_ai_reply_jobs_status"),             // 알 수 없는 상태
                new Case("QUEUED", -1, false, null, null, false, "ck_ai_reply_jobs_attempt"));        // 음수 attempt
        for (Case c : cases) {
            String label = c.toString();
            // 같은 (agent, trigger) 유일 제약을 피하려고 사례마다 새 트리거 답글을 만든다.
            UUID t = db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "t", "ACTIVE", OffsetDateTime.now(), null, null);
            if (c.valid()) {
                assertAccepted(() -> insertJob(UUID.randomUUID(), t, c.status(), c.attempt(), c.lease(), c.failure(), c.reserved()));
            } else {
                assertThat(catchThrowable(() -> insertJob(UUID.randomUUID(), t, c.status(), c.attempt(), c.lease(), c.failure(), c.reserved())))
                        .as(label).isNotNull();
                assertViolation(CHECK_VIOLATION, c.constraint(), () -> insertJob(UUID.randomUUID(), t, c.status(), c.attempt(), c.lease(), c.failure(), c.reserved()));
            }
        }
    }

    @Test
    @DisplayName("unique(trigger_comment_id, agent_id): 같은 트리거·에이전트의 두 번째 작업은 uq_ai_reply_jobs_trigger_agent 가 거절한다")
    void jobUniquePerAgentTrigger() {
        newJob();
        assertViolation(UNIQUE_VIOLATION, "uq_ai_reply_jobs_trigger_agent", this::newJob);
    }

    @Test
    @DisplayName("예산 CHECK: 음수·한도 초과·한도 0 은 거절, 한도 경계(reserved+consumed = limit)는 통과")
    void budgetChecks() {
        LocalDate d = LocalDate.of(2026, 10, 30);
        assertAccepted(() -> budget(d, 30, 0, 30));
        assertAccepted(() -> budget(d.plusDays(1), 10, 20, 30));
        assertViolation(CHECK_VIOLATION, "ck_ai_daily_budgets_limit", () -> budget(d.plusDays(2), 20, 11, 30));
        assertViolation(CHECK_VIOLATION, "ck_ai_daily_budgets_nonnegative", () -> budget(d.plusDays(3), -1, 0, 30));
        assertViolation(CHECK_VIOLATION, "ck_ai_daily_budgets_nonnegative", () -> budget(d.plusDays(4), 0, -1, 30));
        assertViolation(CHECK_VIOLATION, "ck_ai_daily_budgets_limit", () -> budget(d.plusDays(5), 0, 0, 0));
    }

    private void budget(LocalDate date, int reserved, int consumed, int limit) {
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values (:d, :r, :c, :l)")
                .param("d", date).param("r", reserved).param("c", consumed).param("l", limit).update();
    }
}
