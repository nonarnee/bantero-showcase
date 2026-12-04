package com.bantero.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DatabaseTest;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * RT-01 (일부). 이 작업에는 JPA 엔티티가 없으므로 "Flyway 마이그레이션이 빈 PostgreSQL 에서 성공한다"까지만 확인한다.
 * 엔티티에 대한 Hibernate ddl-auto=validate 통과는 엔티티 작업에서 완성한다.
 */
class FlywayMigrationTest extends DatabaseTest {

    private static final List<String> TABLES = List.of("accounts", "actors", "ai_daily_budgets", "ai_reply_jobs", "comments", "idempotency_requests", "posts");

    /** 제약은 모두 이름을 명시한다. 자동 생성 이름(예: comments_pkey)이 섞이면 이 집합 비교가 실패한다. */
    private static final Set<String> EXPECTED_CONSTRAINTS = Set.of(
            "pk_actors", "ck_actors_kind", "uq_actors_seed_key",
            "pk_posts", "fk_posts_author", "uq_posts_seed_key",
            "pk_comments", "uq_comments_post_id_id", "uq_comments_thread", "uq_comments_seed_key",
            "fk_comments_post", "fk_comments_author", "fk_comments_thread",
            "ck_comments_root_reply_both_or_neither", "ck_comments_reply_not_self", "ck_comments_root_not_self",
            "ck_comments_status", "ck_comments_state", "ck_comments_body_length",
            "pk_idempotency_requests", "uq_idempotency_requests_comment", "ck_idempotency_requests_hash_length", "fk_idempotency_requests_actor", "fk_idempotency_requests_comment",
            "uq_comments_generated_by_job", "fk_comments_generated_by_job",
            "pk_ai_reply_jobs", "fk_ai_reply_jobs_agent", "fk_ai_reply_jobs_trigger", "uq_ai_reply_jobs_trigger_agent",
            "ck_ai_reply_jobs_status", "ck_ai_reply_jobs_attempt", "ck_ai_reply_jobs_reservation", "ck_ai_reply_jobs_lease", "ck_ai_reply_jobs_failure",
            "ck_ai_reply_jobs_failure_code_format", "ck_ai_reply_jobs_claim_failures", "ck_ai_reply_jobs_claim_failed_count",
            "pk_ai_daily_budgets", "ck_ai_daily_budgets_nonnegative", "ck_ai_daily_budgets_limit",
            // V3(B0-β 계정, CEO 승인 2026-12-03)
            "uq_actors_id_kind",
            "pk_accounts", "uq_accounts_actor", "uq_accounts_email_canonical", "fk_accounts_actor", "ck_accounts_actor_kind",
            "ck_accounts_email_format", "ck_accounts_email_canonical_format", "ck_accounts_password_hash_format", "ck_accounts_terms_version");

    @Test
    @DisplayName("RT-01: 빈 PostgreSQL 에서 Flyway V1·V2·V3 가 성공적으로 적용된다")
    void migrationAppliedSuccessfully() {
        List<String> applied = jdbc.sql("select version || ':' || success from flyway_schema_history where version is not null order by installed_rank")
                .query(String.class).list();
        assertThat(applied).containsExactly("1:true", "2:true", "3:true");
    }

    @Test
    @DisplayName("RT-01: 계약의 테이블만 만들어진다 (게시글·댓글 4개 + AI 작업·예산 2개 + 계정 1개)")
    void onlyStage2TablesExist() {
        List<String> tables = jdbc.sql("select table_name from information_schema.tables where table_schema = 'public' and table_name <> 'flyway_schema_history' order by table_name")
                .query(String.class).list();
        assertThat(tables).containsExactlyElementsOf(TABLES);
    }

    @Test
    @DisplayName("RT-01: 제약 이름이 모두 명시되어 있고 기대한 집합과 정확히 일치한다")
    void constraintNamesAreExplicit() {
        List<String> names = jdbc.sql("""
                select conname from pg_constraint
                where conrelid::regclass::text in ('actors', 'posts', 'comments', 'idempotency_requests', 'ai_reply_jobs', 'ai_daily_budgets', 'accounts')
                """).query(String.class).list();
        assertThat(names).containsExactlyInAnyOrderElementsOf(EXPECTED_CONSTRAINTS);
    }

    @Test
    @DisplayName("RT-01: 커서용 인덱스가 계약대로 존재한다 (부분 인덱스 포함)")
    void cursorIndexesExist() {
        List<String> defs = jdbc.sql("select indexdef from pg_indexes where schemaname = 'public' and indexname in ('ix_comments_roots', 'ix_comments_replies') order by indexname")
                .query(String.class).list();
        assertThat(defs).hasSize(2);
        assertThat(defs.get(0)).contains("(root_comment_id, created_at, id)").doesNotContain("WHERE");
        assertThat(defs.get(1)).contains("(post_id, created_at, id)").contains("WHERE (root_comment_id IS NULL)");
    }

    @Test
    @DisplayName("RT-01: 지연 FK 는 DEFERRABLE INITIALLY DEFERRED 이고 나머지 FK 는 즉시 검사된다")
    void onlyIdempotencyCommentForeignKeyIsDeferred() {
        List<String> deferred = jdbc.sql("select conname from pg_constraint where contype = 'f' and condeferrable and condeferred order by conname")
                .query(String.class).list();
        assertThat(deferred).containsExactly("fk_idempotency_requests_comment");
        Integer deferrableCount = jdbc.sql("select count(*) from pg_constraint where contype = 'f' and condeferrable").query(Integer.class).single();
        assertThat(deferrableCount).isEqualTo(1);
    }
}
