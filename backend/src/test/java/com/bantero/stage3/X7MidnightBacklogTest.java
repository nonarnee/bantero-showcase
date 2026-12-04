package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.RawSession.Outcome;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실험 X7(F7·N4): 정산 R 에서 전날(day1) 한도를 꽉 채워 예약된 작업 30개가 자정 뒤(day2) claim 될 때, 그 사이 day2 에 들어온 신규 등록이 오늘 한도를 차지하면
 * 이미 수락한(201 QUEUED) 작업이 FAILED(BUDGET_LIMIT)로 끝나는 것을 확인한다(CEO 승인 정책: 새 날짜 한도가 부족하면 FAILED(BUDGET_LIMIT), 이월·대기 없음).
 * 신규 등록 수 M = 30 / 10 / 0 을 순차 claim 과 8스레드 동시 claim 으로 각각 실행한다. 날짜는 파라미터로 고정한다(Clock 없이 R3.1 의 "트랜잭션당 한 번 계산한 날짜 바인딩"을 흉내).
 */
class X7MidnightBacklogTest extends RExperimentBase {

    private static final LocalDate DAY1 = LocalDate.of(2026, 10, 30);
    private static final LocalDate DAY2 = LocalDate.of(2026, 10, 31);
    private static final int LIMIT = 30;
    private static final int BACKLOG = 30;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    /** R7/R8: 작업 잠금 → (c) day1 해제 → (d) day2 소비 → 1행이면 RUNNING, 0행이면 FAILED(BUDGET_LIMIT). */
    private String claim(Observations log, UUID job) throws Exception {
        try (RawSession s = session("claim", log)) {
            s.select("작업 잠금", RSql.LOCK_JOB, job);
            Outcome release = s.update("(c) day1 해제", RSql.C_RELEASE, DAY1);
            Outcome consume = s.update("(d) day2 소비", RSql.D_CONSUME, DAY2, LIMIT, LIMIT);
            if (release.failed() || consume.failed() || release.rows() != 1) {
                s.rollback();
                return "ERR:" + release.sqlState() + "/" + consume.sqlState() + "/release=" + release.rows();
            }
            String result;
            if (consume.rows() == 1) {
                s.update("RUNNING", RSql.CLAIM_FIRST, job);
                result = "CLAIMED";
            } else {
                s.update("FAILED(BUDGET_LIMIT)", RSql.FAIL_BUDGET_LIMIT, job);
                result = "BUDGET_LIMIT";
            }
            s.commit();
            return result;
        }
    }

    private Map<String, Integer> scenario(int newRegistrations, boolean concurrent, Observations summary) throws Exception {
        resetJobsAndBudgets();
        List<UUID> t = triggers(BACKLOG + newRegistrations);
        seedBudget(DAY1, BACKLOG, 0, LIMIT);
        List<UUID> backlog = new ArrayList<>();
        for (int i = 0; i < BACKLOG; i++) {
            UUID id = UUID.randomUUID();
            insertQueuedJob(id, t.get(i), DAY1);
            backlog.add(id);
        }
        Observations quiet = new Observations("X7", true);
        // 자정이 지난 뒤 day2 에 신규 등록이 먼저 들어온다.
        int accepted = 0;
        for (int i = 0; i < newRegistrations; i++) {
            try (RawSession s = session("신규 등록", quiet)) {
                Outcome reserve = s.update("(a) day2", RSql.A_RESERVE, DAY2, LIMIT, LIMIT);
                if (reserve.rows() == 1) {
                    s.update("작업 INSERT", RSql.INSERT_JOB, UUID.randomUUID(), AI, t.get(BACKLOG + i), DAY2);
                    accepted++;
                }
                s.commit();
            }
        }
        Map<String, Integer> dist = new TreeMap<>();
        if (concurrent) {
            List<Future<String>> futures = new ArrayList<>();
            for (UUID job : backlog) {
                futures.add(pool.submit(() -> claim(quiet, job)));
            }
            for (Future<String> f : futures) {
                dist.merge(f.get(60, TimeUnit.SECONDS), 1, Integer::sum);
            }
        } else {
            for (UUID job : backlog) {
                dist.merge(claim(quiet, job), 1, Integer::sum);
            }
        }
        String day1 = jdbc.sql("select 'reserved=' || reserved_calls || ',consumed=' || consumed_calls from ai_daily_budgets where budget_date_utc = :d").param("d", DAY1).query(String.class).single();
        String day2 = jdbc.sql("select 'reserved=' || reserved_calls || ',consumed=' || consumed_calls from ai_daily_budgets where budget_date_utc = :d").param("d", DAY2).query(String.class).optional().orElse("(행 없음)");
        long failedBudget = jdbc.sql("select count(*) from ai_reply_jobs where status = 'FAILED' and failure_code = 'BUDGET_LIMIT'").query(Long.class).single();
        long running = jdbc.sql("select count(*) from ai_reply_jobs where status = 'RUNNING'").query(Long.class).single();
        long queuedNew = jdbc.sql("select count(*) from ai_reply_jobs where status = 'QUEUED'").query(Long.class).single();
        String mode = concurrent ? "동시 8스레드" : "순차";
        summary.note("M=%d(%s): 신규 수락=%d, backlog 결과=%s, day1=[%s], day2=[%s], FAILED(BUDGET_LIMIT)=%d, RUNNING=%d, QUEUED(신규)=%d".formatted(
                newRegistrations, mode, accepted, dist, day1, day2, failedBudget, running, queuedNew));
        assertNoViolations();
        return dist;
    }

    @Test
    @DisplayName("X7: day1 한도를 꽉 채운 backlog 30개를 자정 뒤 claim — 신규 등록 30/10/0 건에 따라 FAILED(BUDGET_LIMIT) 30/10/0 건, day1 예약은 모두 해제, I4·I5 유지")
    void midnightBacklogVersusNewRegistrations() throws Exception {
        Observations summary = new Observations("X7");
        for (boolean concurrent : new boolean[] {false, true}) {
            Map<String, Integer> full = scenario(30, concurrent, summary);
            assertThat(full.getOrDefault("BUDGET_LIMIT", 0)).as("신규 30건이 day2 한도를 모두 차지").isEqualTo(30);
            assertThat(full.getOrDefault("CLAIMED", 0)).isZero();
            Map<String, Integer> partial = scenario(10, concurrent, summary);
            assertThat(partial.getOrDefault("CLAIMED", 0)).as("day2 한도 30 - 신규 10").isEqualTo(20);
            assertThat(partial.getOrDefault("BUDGET_LIMIT", 0)).isEqualTo(10);
            Map<String, Integer> none = scenario(0, concurrent, summary);
            assertThat(none.getOrDefault("CLAIMED", 0)).isEqualTo(30);
            assertThat(none.getOrDefault("BUDGET_LIMIT", 0)).isZero();
        }
    }
}
