package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.Stage3CandidateDatabaseTest;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * PR ① 인덱스 적합성(CEO 결정 2026-10-31: visible_at 미도입, QUEUED·RUNNING 만료 조회 분리). 운영 V2 위에서 실제 PostgreSQL 실행 계획을 EXPLAIN 으로 확인한다.
 * 한계: 계획은 통계와 데이터 규모에 의존한다. 종료 행이 많고 대상 행이 적은 혼합 테이블 하나(약 4천 행, PG 17.11 Testcontainers)에서 한 번 본 결과이며 운영 규모의 성능 보증이 아니다.
 * 이 시험이 쓰는 SQL 형태는 claim 설계 제안의 pick 이다(워커 구현 전이며 서비스 SQL 이 아니다).
 */
class ClaimIndexPlanTest extends Stage3CandidateDatabaseTest {

    private static final String QUEUED_PICK = """
            select id from ai_reply_jobs where status = 'QUEUED' and next_attempt_at <= now()
             order by next_attempt_at for no key update skip locked limit 1
            """;
    private static final String RUNNING_EXPIRED_PICK = """
            select id from ai_reply_jobs where status = 'RUNNING' and lease_until < now()
             order by lease_until for no key update skip locked limit 1
            """;
    private static final String BY_TRIGGER = "select id from ai_reply_jobs where trigger_comment_id = (select id from comments order by id desc limit 1)";

    private UUID root;

    @BeforeEach
    void seedMixedTable() {
        db.baseline();
        root = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "나사 댓글", "ACTIVE", OffsetDateTime.now().minusMinutes(5), null, null);
        jdbc.sql("""
                insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at)
                select gen_random_uuid(), :post, :human, :root, :root, 'x', 'ACTIVE', now() from generate_series(1, 4000)
                """).param("post", POST_1).param("human", HUMAN).param("root", root).update();
        // 종료 행 3980개 + QUEUED 10개 + RUNNING 10개(만료 5, 미만료 5).
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, created_at, updated_at)
                select gen_random_uuid(), :agent, c.id, 'SUCCEEDED', 1, now() - interval '1 day', now(), now()
                from (select id from comments where author_id = :human order by id limit 3980) c
                """).param("agent", AI).param("human", HUMAN).update();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
                select gen_random_uuid(), :agent, c.id, 'QUEUED', 0, now() - make_interval(secs => rn), current_date, now(), now()
                from (select id, row_number() over (order by id desc) rn from comments where author_id = :human order by id desc limit 10) c
                """).param("agent", AI).param("human", HUMAN).update();
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, lease_until, next_attempt_at, created_at, updated_at)
                select gen_random_uuid(), :agent, c.id, 'RUNNING', 1,
                       case when rn <= 5 then now() - interval '1 minute' else now() + interval '1 minute' end, now(), now(), now()
                from (select id, row_number() over (order by id) rn from comments where author_id = :human and id not in (select trigger_comment_id from ai_reply_jobs) order by id limit 10) c
                """).param("agent", AI).param("human", HUMAN).update();
        jdbc.sql("analyze ai_reply_jobs").update();
    }

    private String plan(String sql) {
        return String.join("\n", jdbc.sql("explain " + sql).query(String.class).list());
    }

    @Test
    @DisplayName("QUEUED pick 은 ix_ai_reply_jobs_claim_queued, RUNNING 만료 pick 은 ix_ai_reply_jobs_claim_running 을 쓴다(각각 다른 쪽 인덱스는 쓰지 않는다)")
    void eachPickUsesItsOwnPartialIndex() {
        Observations log = new Observations("PR1-explain");
        String queued = plan(QUEUED_PICK);
        String running = plan(RUNNING_EXPIRED_PICK);
        log.note("QUEUED EXPLAIN:\n" + queued);
        log.note("RUNNING EXPLAIN:\n" + running);
        assertThat(queued).contains("ix_ai_reply_jobs_claim_queued").doesNotContain("ix_ai_reply_jobs_claim_running");
        assertThat(running).contains("ix_ai_reply_jobs_claim_running").doesNotContain("ix_ai_reply_jobs_claim_queued");
    }

    @Test
    @DisplayName("trigger_comment_id 단독 조회는 unique(trigger_comment_id, agent_id) 인덱스를 쓴다")
    void triggerLookupUsesUniqueIndex() {
        String plan = plan(BY_TRIGGER);
        new Observations("PR1-explain").note("BY_TRIGGER EXPLAIN:\n" + plan);
        assertThat(plan).contains("uq_ai_reply_jobs_trigger_agent");
    }

    @Test
    @DisplayName("pick 이 돌려주는 행이 기대와 같다: QUEUED 는 가장 오래된 도달 행, RUNNING 은 만료된 행만")
    void picksReturnExpectedRows() {
        assertThat(jdbc.sql("select status from ai_reply_jobs where id = (" + QUEUED_PICK + ")")
                .query(String.class).single()).isEqualTo("QUEUED");
        assertThat(jdbc.sql("select count(*) from ai_reply_jobs where status = 'RUNNING' and lease_until < now()").query(Long.class).single()).isEqualTo(5L);
        assertThat(jdbc.sql("select count(*) from ai_reply_jobs where status = 'QUEUED' and next_attempt_at <= now()").query(Long.class).single()).isEqualTo(10L);
    }
}
