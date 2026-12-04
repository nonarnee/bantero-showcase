package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.HeldTransaction;
import com.bantero.support.PausePoints;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * PR ④ 서비스 수준 동시성 시험의 공통 기반. 운영 claim·완료·기록·등록·삭제 서비스를 그대로 쓰고, 락 대기는 {@link HeldTransaction}·{@link PausePoints}
 * 로 만든 뒤 {@code pg_stat_activity} 로 "의도한 문장이 락에서 기다리는지" 확인한다(sleep 으로 순서를 가정하지 않는다). 모든 스레드는 제한 시간 안에 끝나야 한다.
 * 감사 {@link #assertAudit} 는 계약 stage3-api-db.md §3.1.4 의 I1~I5·I7 을 DB 에서 직접 세고, I6(슬롯당 정산 1회, 토큰 규칙)은 구조 규칙이라 I4·I5 일치로만 간접 확인한다.
 */
abstract class AiConcurrencyTestBase extends AiWorkerTestBase {

    protected static final long TIMEOUT_SECONDS = 30;

    @Autowired protected DataSource dataSource;
    protected ExecutorService pool;

    @BeforeEach
    void installPausePoints() {
        pool = Executors.newFixedThreadPool(12);
        PausePoints.install(jdbc);
    }

    @AfterEach
    void shutdownPool() throws Exception {
        try {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)).as("모든 시험 스레드가 제한 시간 안에 끝난다").isTrue();
        } finally {
            PausePoints.uninstall(jdbc); // 위 단언이 실패해도 정지점 트리거가 다른 시험에 남지 않게 한다
        }
    }

    /** 예산 행을 쥐고 있는 외부 트랜잭션(행이 없으면 시험이 잘못된 것). */
    protected HeldTransaction holdBudget(LocalDate d) throws Exception {
        return new HeldTransaction(transactionManager, pool, () ->
                jdbc.sql("select budget_date_utc from ai_daily_budgets where budget_date_utc = :d for no key update").param("d", d).query(LocalDate.class).single());
    }

    /** 다른 연결에서 {@code select 1 from ai_daily_budgets where budget_date_utc = ? for MODE nowait}. 락을 얻으면 "granted", 충돌이면 "55P03". 행이 없으면 시험이 잘못된 것이다. */
    protected String probeBudget(LocalDate d, String mode) throws Exception {
        assertThat(mode).isIn("key share", "share", "no key update", "update");
        try (java.sql.Connection c = dataSource.getConnection();
             var st = c.prepareStatement("select 1 from ai_daily_budgets where budget_date_utc = ? for " + mode + " nowait")) {
            st.setObject(1, d);
            try (var rs = st.executeQuery()) {
                assertThat(rs.next()).as("탐침 대상 예산 행이 있어야 한다: %s", d).isTrue();
                return "granted";
            }
        } catch (java.sql.SQLException e) {
            if ("55P03".equals(e.getSQLState())) {
                return "55P03";
            }
            throw e;
        }
    }

    /** 작업 행을 쥐고 있는 외부 트랜잭션. */
    protected HeldTransaction holdJob(UUID jobId) throws Exception {
        return new HeldTransaction(transactionManager, pool, () ->
                jdbc.sql("select id from ai_reply_jobs where id = :id for no key update").param("id", jobId).query(UUID.class).single());
    }

    protected static final AiReplyResult.Reply REPLY = new AiReplyResult.Reply("동시성 시험 답글이에요.", "stub-test", "stub-v1");

    protected CompletionOutcome complete(ClaimResult.Claimed c) {
        return completer.completeReply(c, REPLY.text(), REPLY, java.util.List.of(), completer.newDeadline());
    }

    /** 계약 §3.1.4 불변식 I1~I5·I7 (I6 은 클래스 설명 참고). 모든 동시 작업이 끝난 뒤에 부른다. */
    protected void assertAudit(String when) {
        assertAudit(when, 0);
    }

    /** seededConsumed: 시험이 예산 행에 직접 심은 소비 수(작업의 attempt 와 짝이 없으므로 I5 에서 뺀다). */
    protected void assertAudit(String when, long seededConsumed) {
        assertThat(count("select count(*) from ai_daily_budgets where reserved_calls < 0 or consumed_calls < 0")).as(when + " I1").isZero();
        assertThat(count("select count(*) from ai_daily_budgets where reserved_calls + consumed_calls > limit_calls")).as(when + " I2").isZero();
        assertThat(count("select count(*) from ai_reply_jobs where reserved_budget_date is not null and (status <> 'QUEUED' or attempt_count > 0)")).as(when + " I3").isZero();
        assertThat(count("""
                select count(*) from ai_daily_budgets b
                 where b.reserved_calls <> (select count(*) from ai_reply_jobs j where j.reserved_budget_date = b.budget_date_utc)
                """)).as(when + " I4(예산 행 기준)").isZero();
        assertThat(count("""
                select count(*) from ai_reply_jobs j
                 where j.reserved_budget_date is not null
                   and not exists (select 1 from ai_daily_budgets b where b.budget_date_utc = j.reserved_budget_date)
                """)).as(when + " I4(작업 기준: 예약 날짜의 예산 행이 있다)").isZero();
        assertThat(count("select coalesce(sum(consumed_calls), 0) from ai_daily_budgets") - seededConsumed)
                .as(when + " I5").isEqualTo(count("select coalesce(sum(attempt_count), 0) from ai_reply_jobs"));
        assertThat(count("""
                select count(*) from ai_reply_jobs j
                 where (j.status = 'SUCCEEDED' and (select count(*) from comments c where c.generated_by_job_id = j.id) <> 1)
                    or (j.status <> 'SUCCEEDED' and exists (select 1 from comments c where c.generated_by_job_id = j.id))
                """)).as(when + " I7").isZero();
    }
}
