package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.Stage3CandidateDatabaseTest;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 정산 R 동시성 실험의 공통 기반(실험 전용). 후보 스키마 컨텍스트 위에서 직접 연결 세션을 만들고, 락 대기와 교착을 기록하고, 정합성 불변식(계약 §3.1.4 I1~I5)을 감사한다.
 * 운영 코드·운영 마이그레이션과 무관하다.
 */
abstract class RExperimentBase extends Stage3CandidateDatabaseTest {

    @Autowired PostgreSQLContainer postgres;

    /** 시험이 만든 나사 원댓글(모든 트리거 답글의 부모). */
    protected UUID aiRoot;
    private final List<UUID> triggers = new ArrayList<>();

    @BeforeEach
    void seedBaseline() {
        db.baseline();
        aiRoot = db.comment(UUID.randomUUID(), POST_1, AI, null, null, "나사 댓글", "ACTIVE", OffsetDateTime.now().minusMinutes(10), null, null);
        triggers.clear();
    }

    /** 사람 답글(트리거) n 개를 보장한다. 이미 있으면 재사용한다(작업만 지우고 다시 쓴다). */
    protected List<UUID> triggers(int n) {
        while (triggers.size() < n) {
            triggers.add(db.comment(UUID.randomUUID(), POST_1, HUMAN, aiRoot, aiRoot, "사람 답글 " + triggers.size(), "ACTIVE", OffsetDateTime.now().minusMinutes(5), null, null));
        }
        return triggers.subList(0, n);
    }

    protected RawSession session(String name, Observations log) throws SQLException {
        return RawSession.direct(name, postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), log);
    }

    /** 라운드 사이에 작업·예산·AI 결과 댓글을 비운다(트리거 댓글은 유지). */
    protected void resetJobsAndBudgets() {
        jdbc.sql("delete from comments where generated_by_job_id is not null").update();
        jdbc.sql("delete from ai_reply_jobs").update();
        jdbc.sql("delete from ai_daily_budgets").update();
        jdbc.sql("update comments set status = 'ACTIVE', body = '사람 답글', deleted_at = null where id <> :root and author_id = :human")
                .param("root", aiRoot).param("human", HUMAN).update();
    }

    protected void seedBudget(java.time.LocalDate day, int reserved, int consumed, int limit) {
        jdbc.sql("insert into ai_daily_budgets(budget_date_utc, reserved_calls, consumed_calls, limit_calls) values (:d, :r, :c, :l)")
                .param("d", day).param("r", reserved).param("c", consumed).param("l", limit).update();
    }

    protected void insertQueuedJob(UUID id, UUID trigger, java.time.LocalDate reservedDay) {
        jdbc.sql("""
                insert into ai_reply_jobs(id, agent_id, trigger_comment_id, status, attempt_count, next_attempt_at, reserved_budget_date, created_at, updated_at)
                values (:id, :agent, :trigger, 'QUEUED', 0, now(), :d, now(), now())
                """).param("id", id).param("agent", AI).param("trigger", trigger).param("d", reservedDay).update();
    }

    /**
     * 정합성 불변식 감사. 위반 설명 목록을 돌려준다(비어 있어야 정상).
     * I1·I2·I3 은 후보 CHECK 가 DB 에서 지키므로 여기서는 I4(날짜별 예약 수 = 예약을 쥔 작업 수)와 I5(소비 합 = 시도 합)를 계산한다.
     */
    protected List<String> auditViolations() {
        List<String> violations = new ArrayList<>();
        var i4 = jdbc.sql("""
                select coalesce(b.budget_date_utc, j.d) as d, coalesce(b.reserved_calls, 0) as reserved, coalesce(j.n, 0) as holders
                from ai_daily_budgets b
                full join (select reserved_budget_date d, count(*) n from ai_reply_jobs where reserved_budget_date is not null group by 1) j
                  on j.d = b.budget_date_utc
                where coalesce(b.reserved_calls, 0) <> coalesce(j.n, 0)
                """).query((rs, i) -> "I4 위반 날짜=%s reserved=%d 예약보유작업=%d".formatted(rs.getObject(1), rs.getInt(2), rs.getInt(3))).list();
        violations.addAll(i4);
        long consumed = jdbc.sql("select coalesce(sum(consumed_calls), 0) from ai_daily_budgets").query(Long.class).single();
        long attempts = jdbc.sql("select coalesce(sum(attempt_count), 0) from ai_reply_jobs").query(Long.class).single();
        if (consumed != attempts) {
            violations.add("I5 위반 sum(consumed)=%d sum(attempt_count)=%d".formatted(consumed, attempts));
        }
        return violations;
    }

    protected long deadlockCount() {
        return jdbc.sql("select deadlocks from pg_stat_database where datname = current_database()").query(Long.class).single();
    }

    /** 락 대기 표본 수집기. 라운드 동안 pg_stat_activity 의 Lock 대기 세션 수를 짧은 주기로 센다. */
    protected final class LockWaitSampler implements AutoCloseable {
        private final AtomicBoolean stop = new AtomicBoolean();
        private final AtomicInteger samplesWithWait = new AtomicInteger();
        private final AtomicInteger maxWaiters = new AtomicInteger();
        private final AtomicLong samples = new AtomicLong();
        private final Set<String> waitingStatements = java.util.Collections.synchronizedSet(new LinkedHashSet<>());
        private final Thread thread;

        LockWaitSampler() {
            thread = new Thread(() -> {
                while (!stop.get()) {
                    try {
                        var rows = jdbc.sql("""
                                select left(regexp_replace(query, '\\s+', ' ', 'g'), 70) from pg_stat_activity
                                where wait_event_type = 'Lock' and datname = current_database()
                                """).query(String.class).list();
                        samples.incrementAndGet();
                        if (!rows.isEmpty()) {
                            samplesWithWait.incrementAndGet();
                            maxWaiters.accumulateAndGet(rows.size(), Math::max);
                            waitingStatements.addAll(rows);
                        }
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        return;
                    } catch (RuntimeException e) {
                        // 표본 수집 실패는 실험 결과에 영향을 주지 않는다.
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        int samplesWithWait() { return samplesWithWait.get(); }
        int maxWaiters() { return maxWaiters.get(); }
        long samples() { return samples.get(); }
        Set<String> waitingStatements() { return new LinkedHashSet<>(waitingStatements); }

        @Override
        public void close() throws Exception {
            stop.set(true);
            thread.join(2000);
        }
    }

    protected void assertNoViolations() {
        assertThat(auditViolations()).as("정합성 불변식 위반").isEmpty();
    }
}
