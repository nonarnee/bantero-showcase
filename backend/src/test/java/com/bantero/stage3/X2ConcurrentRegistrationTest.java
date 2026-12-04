package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.RawSession.Outcome;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실험 X2(RT-40 의 R 쪽): 40세션이 동시에 정산 R 의 등록((a) 예약 + 1행이면 작업 INSERT)을 하는데 일일 한도가 30 일 때,
 * 작업은 정확히 30개, 거절(NOT_SCHEDULED)은 10개이고 예약은 30, CHECK 위반·교착·실패가 없는가. 20라운드(첫 행 생성 경쟁 포함, 행이 없는 상태에서 시작).
 * T안(등록 시 읽기만) 의 40건 오버슈트는 R 채택으로 실행하지 않았다. 직접 연결 40개를 쓴다(앱 풀 크기와 무관).
 */
class X2ConcurrentRegistrationTest extends RExperimentBase {

    private static final LocalDate DAY = LocalDate.of(2026, 10, 30);
    private static final int SESSIONS = 40;
    private static final int LIMIT = 30;
    private static final int ROUNDS = 20;

    private final ExecutorService pool = Executors.newFixedThreadPool(SESSIONS);

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("X2: 40세션 동시 등록(한도 30)을 20라운드 — 작업 30·거절 10·예약 30, SQL 오류·교착·불변식 위반 없음")
    void fortyConcurrentRegistrations() throws Exception {
        Observations summary = new Observations("X2");
        List<UUID> t = triggers(SESSIONS);
        long deadlocksBefore = deadlockCount();
        List<String> failures = new ArrayList<>();
        int roundsWithWait = 0;
        int maxWaiters = 0;
        java.util.Set<String> waitingStatements = new java.util.LinkedHashSet<>();
        java.util.Map<String, Integer> distribution = new java.util.TreeMap<>();

        for (int roundIndex = 0; roundIndex < ROUNDS; roundIndex++) {
            final int round = roundIndex;
            resetJobsAndBudgets();
            Observations log = round == 0 ? new Observations("X2-round0") : new Observations("X2", true);
            CountDownLatch ready = new CountDownLatch(SESSIONS);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            try (LockWaitSampler sampler = new LockWaitSampler()) {
                for (int i = 0; i < SESSIONS; i++) {
                    final int n = i;
                    futures.add(pool.submit(() -> {
                        try (RawSession s = session("세션" + n, round == 0 && n < 3 ? log : new Observations("X2", true))) {
                            ready.countDown();
                            go.await();
                            Outcome reserve = s.update("(a) 예약", RSql.A_RESERVE, DAY, LIMIT, LIMIT);
                            if (reserve.failed()) {
                                s.rollback();
                                return "ERR:" + reserve.sqlState();
                            }
                            String result = "NOT_SCHEDULED";
                            if (reserve.rows() == 1) {
                                Outcome insert = s.update("작업 INSERT", RSql.INSERT_JOB, UUID.randomUUID(), AI, t.get(n), DAY);
                                if (insert.failed()) {
                                    s.rollback();
                                    return "ERR:" + insert.sqlState();
                                }
                                result = "ACCEPTED";
                            }
                            s.commit();
                            return result;
                        }
                    }));
                }
                assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                int accepted = 0;
                int rejected = 0;
                int errors = 0;
                for (Future<String> f : futures) {
                    String r;
                    try {
                        r = f.get(60, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        r = "HANG_OR_EXCEPTION:" + e.getClass().getSimpleName();
                    }
                    if (r.equals("ACCEPTED")) accepted++;
                    else if (r.equals("NOT_SCHEDULED")) rejected++;
                    else {
                        errors++;
                        failures.add("라운드 " + round + ": " + r);
                    }
                }
                distribution.merge("accepted=%d rejected=%d errors=%d".formatted(accepted, rejected, errors), 1, Integer::sum);
                if (sampler.samplesWithWait() > 0) roundsWithWait++;
                maxWaiters = Math.max(maxWaiters, sampler.maxWaiters());
                waitingStatements.addAll(sampler.waitingStatements());
            }
            long jobs = jdbc.sql("select count(*) from ai_reply_jobs").query(Long.class).single();
            String budget = jdbc.sql("select 'reserved=' || reserved_calls || ',consumed=' || consumed_calls || ',limit=' || limit_calls from ai_daily_budgets where budget_date_utc = :d")
                    .param("d", DAY).query(String.class).single();
            if (jobs != LIMIT || !budget.equals("reserved=30,consumed=0,limit=30")) {
                failures.add("라운드 %d: jobs=%d budget=%s".formatted(round, jobs, budget));
            }
            failures.addAll(auditViolations().stream().map(v -> "라운드 " + round + " " + v).toList());
            if (round == 0) {
                summary.note("라운드0 최종: jobs=%d, %s".formatted(jobs, budget));
            }
        }
        long deadlocks = deadlockCount() - deadlocksBefore;
        summary.note("라운드=%d, 세션=%d, 락 대기가 관찰된 라운드=%d, 최대 동시 대기 세션=%d".formatted(ROUNDS, SESSIONS, roundsWithWait, maxWaiters));
        summary.note("대기한 문장: " + waitingStatements);
        distribution.forEach((k, v) -> summary.note("라운드 결과 분포 " + v + "회: " + k));
        summary.note("pg_stat_database.deadlocks 증가=" + deadlocks + ", 실패·불변식 위반=" + failures.size());
        failures.stream().limit(10).forEach(f -> summary.note("실패 예: " + f));
        assertThat(failures).isEmpty();
        assertThat(deadlocks).isZero();
    }
}
