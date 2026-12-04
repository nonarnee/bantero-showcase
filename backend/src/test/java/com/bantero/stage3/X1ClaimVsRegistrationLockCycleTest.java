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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실험 X1(E5): 정산 R 의 자정 뒤 claim(D→E, 예산 행 두 개를 날짜 오름차순으로 잠금)과 등록(E 행 하나)이 같은 예산 행을 두고 경쟁할 때 교착이 생기는가.
 * 세션 4개를 라운드마다 무작위 지연으로 동시에 시작해 200라운드 반복한다. 매 라운드 후 불변식 I4·I5 를 감사하고 교착(40P01, pg_stat_database.deadlocks)과 멈춤을 센다.
 * 한도 L=5 로 낮춰 마지막 슬롯 경쟁을 만든다. 결과는 "이 PostgreSQL 17.11, 이 세션 구성, 200라운드에서 관찰되지 않았다"이며 교착 부재의 증명이 아니다.
 */
class X1ClaimVsRegistrationLockCycleTest extends RExperimentBase {

    private static final LocalDate DAY1 = LocalDate.of(2026, 10, 30);
    private static final LocalDate DAY2 = LocalDate.of(2026, 10, 31);
    private static final int LIMIT = 5;
    private static final int ROUNDS = 200;

    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    private static void jitter() throws InterruptedException {
        long micros = ThreadLocalRandom.current().nextLong(0, 4000);
        TimeUnit.MICROSECONDS.sleep(micros);
    }

    /** S1: J0 의 claim(자정 뒤): 작업 잠금 → (c) day1 해제 → (d) day2 소비, 성공이면 RUNNING, 한도 가득이면 FAILED(BUDGET_LIMIT). */
    private String claim(RawSession s, UUID job) {
        s.select("작업 잠금", RSql.LOCK_JOB, job);
        Outcome release = s.update("(c) day1 해제", RSql.C_RELEASE, DAY1);
        Outcome consume = s.update("(d) day2 소비", RSql.D_CONSUME, DAY2, LIMIT, LIMIT);
        if (release.failed() || consume.failed()) {
            return "ERR:" + (release.failed() ? release.sqlState() : consume.sqlState());
        }
        if (consume.rows() == 1) {
            s.update("RUNNING", RSql.CLAIM_FIRST, job);
            return "CLAIMED";
        }
        s.update("FAILED(BUDGET_LIMIT)", RSql.FAIL_BUDGET_LIMIT, job);
        return "BUDGET_LIMIT";
    }

    /** 등록: (a) 로 예약하고 1행이면 작업 INSERT. */
    private String register(RawSession s, UUID trigger, LocalDate day) {
        Outcome reserve = s.update("(a) " + day + " 예약", RSql.A_RESERVE, day, LIMIT, LIMIT);
        if (reserve.failed()) {
            return "ERR:" + reserve.sqlState();
        }
        if (reserve.rows() == 1) {
            Outcome insert = s.update("작업 INSERT", RSql.INSERT_JOB, UUID.randomUUID(), AI, trigger, day);
            return insert.failed() ? "ERR:" + insert.sqlState() : "ACCEPTED";
        }
        return "NOT_SCHEDULED";
    }

    private String runSession(String name, Observations log, java.util.function.Function<RawSession, String> body, CountDownLatch go) throws Exception {
        try (RawSession s = session(name, log)) {
            go.await();
            jitter();
            String result = body.apply(s);
            if (result.startsWith("ERR:")) {
                s.rollback();
            } else {
                s.commit();
            }
            return result;
        }
    }

    @Test
    @DisplayName("X1: 자정 뒤 claim(D→E) 대 등록(E)·지연 등록(D) 4세션을 200라운드 — 교착·멈춤 없음, 매 라운드 I4·I5 유지, 슬롯 경쟁 결과 분포 기록")
    void claimVersusRegistrationLockCycle() throws Exception {
        Observations summary = new Observations("X1");
        List<UUID> t = triggers(7);
        long deadlocksBefore = deadlockCount();
        Map<String, Integer> outcomes = new TreeMap<>();
        int roundsWithWait = 0;
        int maxWaiters = 0;
        long totalSamples = 0;
        java.util.Set<String> waitingStatements = new java.util.LinkedHashSet<>();
        List<String> failures = new ArrayList<>();

        for (int round = 0; round < ROUNDS; round++) {
            resetJobsAndBudgets();
            UUID j0 = UUID.randomUUID();
            seedBudget(DAY1, 1, 0, LIMIT);
            seedBudget(DAY2, 3, 0, LIMIT);
            insertQueuedJob(j0, t.get(0), DAY1);
            for (int d = 1; d <= 3; d++) {
                insertQueuedJob(UUID.randomUUID(), t.get(d), DAY2);
            }
            Observations log = round < 2 ? new Observations("X1-round" + round) : new Observations("X1", true);
            CountDownLatch go = new CountDownLatch(1);
            List<Callable<String>> work = List.of(
                    () -> runSession("S1(claim)", log, s -> claim(s, j0), go),
                    () -> runSession("S2(등록 day2)", log, s -> register(s, t.get(4), DAY2), go),
                    () -> runSession("S3(등록 day2)", log, s -> register(s, t.get(5), DAY2), go),
                    () -> runSession("S4(지연 등록 day1)", log, s -> register(s, t.get(6), DAY1), go));
            List<Future<String>> futures = new ArrayList<>();
            String key;
            try (LockWaitSampler sampler = new LockWaitSampler()) {
                for (Callable<String> w : work) {
                    futures.add(pool.submit(w));
                }
                go.countDown();
                List<String> results = new ArrayList<>();
                for (Future<String> f : futures) {
                    try {
                        results.add(f.get(30, TimeUnit.SECONDS));
                    } catch (Exception e) {
                        results.add("HANG_OR_EXCEPTION:" + e.getClass().getSimpleName());
                    }
                }
                key = String.join("|", results);
                if (sampler.samplesWithWait() > 0) {
                    roundsWithWait++;
                }
                maxWaiters = Math.max(maxWaiters, sampler.maxWaiters());
                totalSamples += sampler.samples();
                waitingStatements.addAll(sampler.waitingStatements());
            }
            outcomes.merge(key, 1, Integer::sum);
            if (key.contains("ERR:") || key.contains("HANG")) {
                failures.add("라운드 " + round + ": " + key);
            }
            List<String> violations = auditViolations();
            if (!violations.isEmpty()) {
                failures.add("라운드 " + round + " 불변식: " + violations);
            }
        }
        long deadlocks = deadlockCount() - deadlocksBefore;
        summary.note("라운드=%d, 락 대기가 관찰된 라운드=%d, 최대 동시 대기 세션=%d, 표본 수=%d".formatted(ROUNDS, roundsWithWait, maxWaiters, totalSamples));
        summary.note("대기한 문장 종류: " + waitingStatements);
        summary.note("pg_stat_database.deadlocks 증가=" + deadlocks + ", 실패·멈춤·불변식 위반=" + failures.size());
        outcomes.forEach((k, v) -> summary.note("결과 분포 " + v + "회: " + k));
        failures.stream().limit(10).forEach(f -> summary.note("실패 예: " + f));
        assertThat(failures).as("실패·멈춤·불변식 위반").isEmpty();
        assertThat(deadlocks).as("교착 감지 횟수").isZero();
    }
}
