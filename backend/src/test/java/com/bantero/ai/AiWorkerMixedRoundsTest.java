package com.bantero.ai;

import static com.bantero.support.DbFixtures.HUMAN;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.comment.CommentDeleteService;
import com.bantero.support.DeadlockProbe;
import com.bantero.support.HeldTransaction;
import com.bantero.support.MutableClock;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * RT-48: 서비스 수준 혼합 동시성 라운드. 운영 등록(MockMvc)·claim(시계가 다른 둘)·완료·삭제·종결 기록·감사 읽기를 K 라운드, 라운드마다 한꺼번에 시작시킨다.
 * 시계는 DAY1 23:50 에서 라운드당 100초씩 전진해 자정을 건너고 lease(90초)가 지난 RUNNING 은 다음 라운드에 복구된다.
 * <b>고정 시드는 라운드의 작업 구성을 고정할 뿐이며 스레드 인터리빙은 결정적이지 않다.</b> 그래서 (1) 경합이 실제로 있었는지(락 대기 세션 표본), (2) 어떤 결과들이 나왔는지를 함께 단언한다.
 * <b>날짜 횡단 락 순서(D&lt;E·D&gt;E 분기)는 이 시험이 거의 만들지 못한다</b>: 작업은 가시 시각(등록 시각) 이후에만 집히므로 D&gt;E 는 구조적으로 발생하지 않고(P1 시계 차이 시험은 가시 시각을 직접 앞당긴다), 시계가 늦은 claim 은 자정 부근 라운드에서만 날짜가 엇갈린다. 그 분기는 {@code AiWorkerMidnightInterleavingTest} 의 시계 차이 시험이 맡는다.
 * 합격 조건: 모든 스레드가 제한 시간 안에 끝남, 예외 없음(특히 40P01), pg_stat_database.deadlocks 증가 0, 라운드마다 I1~I5·I7 유지.
 * 확률 시험이며 교착 부재의 증명이 아니다.
 */
class AiWorkerMixedRoundsTest extends AiConcurrencyTestBase {

    private static final int ROUNDS = 30;
    private static final long SEED = 20261117L;
    private static final Instant START = Instant.parse("2026-11-01T23:50:00Z");

    @Autowired CommentDeleteService deleteService;
    @Autowired AiWorkerRepository repo;
    @Autowired AiSettings aiSettings;
    @Autowired AiWorkerSettings workerSettings;
    @Autowired ClaimFailureGuard failureGuard;

    private final List<UUID> triggerComments = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();

    private void tally(String label) {
        outcomes.computeIfAbsent(label, k -> new AtomicInteger()).incrementAndGet();
    }

    private String register() throws Exception {
        JsonNode res = sendExpecting(201, UUID.randomUUID(), "혼합 라운드 " + UUID.randomUUID(), nasaRoot);
        String st = res.get("aiReply").get("status").asText();
        if ("QUEUED".equals(st)) {
            triggerComments.add(UUID.fromString(res.get("comment").get("id").asText()));
        }
        return "REGISTER_" + st;
    }

    private String claimAndFinish(AiJobClaimer c, long opSeed) {
        ClaimResult res = c.claim();
        if (!(res instanceof ClaimResult.Claimed claimed)) {
            return "CLAIM_" + res.getClass().getSimpleName();
        }
        return switch (new Random(opSeed).nextInt(4)) {
            case 0, 1 -> "COMPLETE_" + complete(claimed);
            case 2 -> "TRANSIENT_" + completer.transientFailure(claimed, completer.newDeadline());
            default -> "ABANDON"; // RUNNING 으로 두어 lease 만료 뒤 복구 경로를 만든다
        };
    }

    private String deleteSome(long opSeed) {
        List<UUID> candidates = new ArrayList<>(triggerComments);
        if (candidates.isEmpty()) {
            return "DELETE_NONE";
        }
        UUID target = candidates.get(new Random(opSeed).nextInt(candidates.size()));
        if (!triggerComments.remove(target)) {
            return "DELETE_RACED"; // 같은 라운드의 다른 삭제가 먼저 가져갔다
        }
        deleteService.delete(HUMAN, target);
        return "DELETE";
    }

    /** 종결 후보: 라운드 시작 시점의 작업 상태(seen)를 잡아 두고 라운드 중에 기록을 시도한다(낡은 seen 이 되면 SUPERSEDED 등으로 끝난다). */
    private record Termination(UUID jobId, ClaimSeen seen) {}

    private Termination pickTermination(Random rnd) {
        List<Map<String, Object>> rows = jdbc.sql("select id from ai_reply_jobs where status in ('QUEUED','RUNNING') order by id").query().listOfRows();
        if (rows.isEmpty()) {
            return null;
        }
        UUID id = (UUID) rows.get(rnd.nextInt(rows.size())).get("id");
        jdbc.sql("update ai_reply_jobs set claim_failure_count = 2 where id = :id and status in ('QUEUED','RUNNING')").param("id", id).update();
        Map<String, Object> row = job(id);
        LocalDate reserved = row.get("reserved_budget_date") == null ? null : ((java.sql.Date) row.get("reserved_budget_date")).toLocalDate();
        return new Termination(id, new ClaimSeen((String) row.get("status"), ((Number) row.get("attempt_count")).intValue(), 2, reserved));
    }

    /** REPEATABLE READ 읽기 전용 스냅샷에서 감사한다(계약의 감사 방식). 라운드 중 어느 시점의 스냅샷도 불변식을 만족해야 한다. */
    private String snapshotAudit() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.setReadOnly(true);
        tx.executeWithoutResult(st -> assertAudit("라운드 중 스냅샷"));
        return "SNAPSHOT_AUDIT";
    }

    @Test
    @DisplayName("RT-48: 등록·claim 둘(시계 차이)·완료·삭제·종결·스냅샷 감사를 30 라운드 혼합 — 모든 스레드 제한 시간 내 종료, 예외·40P01 0건, deadlocks 증가 0, 라운드마다 I1~I5·I7 유지, 경합 표본 확인")
    void mixedRoundsKeepInvariantsWithoutDeadlock() throws Exception {
        Random rnd = new Random(SEED);
        MutableClock skewed = new MutableClock(START.minusSeconds(20 * 60));
        AiJobClaimer skewedClaimer = new AiJobClaimer(repo, aiSettings, workerSettings, skewed, transactionManager);
        long deadlocksBefore = DeadlockProbe.settled(jdbc);

        // 경합이 실제로 있었는지: 락에서 기다리는 세션 수를 별도 연결로 표본한다.
        AtomicInteger maxWaiters = new AtomicInteger();
        AtomicInteger samplesWithWaiters = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean stopSampling = new java.util.concurrent.atomic.AtomicBoolean();
        Future<?> sampler = pool.submit(() -> {
            while (!stopSampling.get()) {
                long n = jdbc.sql("select count(*) from pg_stat_activity where wait_event_type = 'Lock' and datname = current_database()").query(Long.class).single();
                if (n > 0) {
                    samplesWithWaiters.incrementAndGet();
                    maxWaiters.accumulateAndGet((int) n, Math::max);
                }
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });

        List<String> failures = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            Instant now = START.plusSeconds(100L * round);
            clock.set(now);
            skewed.set(now.minusSeconds(20 * 60));
            Termination term = round % 3 == 0 ? pickTermination(rnd) : null;
            ClaimFailureRecorder recorder = new ClaimFailureRecorder(repo, transactionManager, clock,
                    new ClaimFailureRecordSettings(true, 10_000, 15_000, 2, 5000, 60, 300, true), failureGuard);

            List<Callable<String>> ops = new ArrayList<>();
            int registrations = 1 + rnd.nextInt(2);
            for (int i = 0; i < registrations; i++) {
                ops.add(this::register);
            }
            int claims = 1 + rnd.nextInt(2);
            for (int i = 0; i < claims; i++) {
                long s = rnd.nextLong();
                ops.add(() -> claimAndFinish(claimer, s));
            }
            long skewSeed = rnd.nextLong();
            ops.add(() -> claimAndFinish(skewedClaimer, skewSeed));
            long delSeed = rnd.nextLong();
            if (round > 0 && rnd.nextInt(3) > 0) {
                ops.add(() -> deleteSome(delSeed));
            }
            if (term != null) {
                ops.add(() -> "TERMINATE_" + recorder.record(term.jobId(), term.seen()).outcome());
            }
            ops.add(this::snapshotAudit);

            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (Callable<String> op : ops) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return op.call();
                }));
            }
            go.countDown();
            for (Future<String> f : futures) {
                try {
                    tally(f.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } catch (ExecutionException e) {
                    failures.add("round " + round + ": " + describe(e.getCause()));
                } catch (java.util.concurrent.TimeoutException e) {
                    failures.add("round " + round + ": 제한 시간 초과(멈춤 의심)");
                }
            }
            assertThat(failures).as("예외 없음(특히 40P01)").isEmpty();
            assertAudit("round " + round);
        }
        stopSampling.set(true);
        sampler.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(DeadlockProbe.settled(jdbc)).as("pg_stat_database.deadlocks 증가 없음").isEqualTo(deadlocksBefore);
        Map<String, Integer> histogram = new TreeMap<>();
        outcomes.forEach((k, v) -> histogram.put(k, v.get()));
        System.out.println("[RT-48] 결과 분포 " + histogram + " / 락 대기 표본 " + samplesWithWaiters.get() + "회, 최대 동시 대기 " + maxWaiters.get());
        assertThat(samplesWithWaiters.get()).as("라운드 중 락 대기가 실제로 관찰됐다(경합 없이 통과한 시험이 아니다)").isPositive();
        assertThat(histogram.getOrDefault("REGISTER_QUEUED", 0)).as("등록이 실제로 작업을 만들었다").isPositive();
        assertThat(histogram.getOrDefault("COMPLETE_APPLIED", 0)).as("정상 완료(취소 종결 제외)가 실제로 일어났다").isPositive();
        assertThat(histogram.getOrDefault("DELETE", 0)).as("삭제가 실제로 일어났다(DELETE_NONE·DELETE_RACED 제외)").isPositive();
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getClass().getSimpleName()).append(": ").append(c.getMessage());
            if (c instanceof SQLException sql) {
                sb.append(" [SQLState ").append(sql.getSQLState()).append(']');
            }
            sb.append(" <- ");
        }
        return sb.toString();
    }

    // ---- 교착 판정 도구의 양성 대조 ----

    private static String lockRow(Connection c, UUID jobId) {
        try (var st = c.prepareStatement("select 1 from ai_reply_jobs where id = ? for update")) {
            st.setObject(1, jobId);
            st.execute();
            return "ok";
        } catch (SQLException e) {
            return e.getSQLState();
        }
    }

    @Test
    @DisplayName("양성 대조: 두 연결이 작업 행 둘을 엇갈려 잠그면 정확히 한쪽이 40P01 이 되고 pg_stat_database.deadlocks 가 1 늘어난다 — 위 라운드 시험의 교착 0 판정이 실제 교착을 감지할 수 있다는 근거")
    void deadlockProbeDetectsRealDeadlock() throws Exception {
        Trigger a = trigger();
        Trigger b = trigger();
        long before = DeadlockProbe.settled(jdbc);
        try (Connection c1 = dataSource.getConnection(); Connection c2 = dataSource.getConnection()) {
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            assertThat(lockRow(c1, a.jobId())).isEqualTo("ok");
            assertThat(lockRow(c2, b.jobId())).isEqualTo("ok");
            Future<String> f1 = pool.submit(() -> lockRow(c1, b.jobId())); // c2 가 쥔 행에서 기다린다
            HeldTransaction.awaitBlocked(jdbc, "from ai_reply_jobs where id = $1 for update");
            Future<String> f2 = pool.submit(() -> lockRow(c2, a.jobId())); // 사이클 완성
            // PostgreSQL 은 교착 희생자의 트랜잭션을 즉시 중단해 락을 풀므로 생존자가 거의 동시에 끝난다: 누가 먼저 끝나는지에 기대지 않고 두 결과를 모두 받는다.
            List<String> results = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
            assertThat(results).as("정확히 한쪽만 교착 희생자(deadlock_timeout 기본 1초 뒤 감지)").containsExactlyInAnyOrder("40P01", "ok");
            c1.rollback();
            c2.rollback();
        }
        assertThat(DeadlockProbe.settled(jdbc)).isEqualTo(before + 1);
    }
}
