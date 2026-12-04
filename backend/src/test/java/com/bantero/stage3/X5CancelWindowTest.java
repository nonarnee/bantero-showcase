package com.bantero.stage3;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import com.bantero.support.RawSession.Selected;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실험 X5: P1(취소 우선)이 "최선 노력"인 창의 크기. 트리거 삭제와 claim→완료가 경쟁할 때 최종 상태 집합이 의도한 셋뿐인지 확인한다.
 *  A: claim 이 삭제를 읽음 → CANCELLED, 소비 0.  B: claim 은 ACTIVE 를 읽고 소비(attempt 1) → 완료가 삭제를 읽음 → CANCELLED, 소비 1(이미 쓴 호출은 소급 취소되지 않음).
 *  C: 완료까지 ACTIVE → SUCCEEDED + AI 댓글(그 뒤 삭제가 커밋돼도 AI 답글은 유지).
 * 자연 타이밍 200라운드와, claim 과 완료 사이에 0~3ms 무작위 지연을 인위로 넣은(창을 넓힌) 200라운드를 따로 센다. 트리거 읽기는 락 없이, 완료는 FOR SHARE 로 읽는다.
 */
class X5CancelWindowTest extends RExperimentBase {

    private static final LocalDate DAY = LocalDate.of(2026, 10, 30);
    private static final int ROUNDS = 200;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    private String claimAndDone(Observations log, UUID trigger, UUID job, boolean widen) throws Exception {
        // 삭제가 claim 보다 먼저 커밋되는 경우(A)도 나오도록 claim 쪽 시작도 무작위로 늦춘다.
        TimeUnit.MICROSECONDS.sleep(ThreadLocalRandom.current().nextLong(0, 8000));
        try (RawSession c = session("C(claim)", log)) {
            Selected st = c.select("트리거 상태(락 없음)", "select status from comments where id = ?", trigger);
            boolean deleted = "DELETED".equals(st.rows().get(0).get(0));
            c.select("작업 잠금", RSql.LOCK_JOB, job);
            if (deleted) {
                c.update("CANCELLED(호출 전 취소)", RSql.CANCEL_QUEUED, job);
                c.update("(c) 해제", RSql.C_RELEASE, DAY);
                c.commit();
                return "A";
            }
            c.update("(b) 예약→소비", RSql.B_CONSUME_RESERVED, DAY);
            c.update("RUNNING", RSql.CLAIM_FIRST, job);
            c.commit();
        }
        if (widen) {
            TimeUnit.MICROSECONDS.sleep(ThreadLocalRandom.current().nextLong(0, 3000));
        }
        try (RawSession d = session("C(완료)", log)) {
            Selected st = d.select("트리거 FOR SHARE", "select c.status from comments c where c.id = ? for share of c", trigger);
            if ("DELETED".equals(st.rows().get(0).get(0))) {
                d.update("fenced CANCELLED(결과 폐기)", RSql.DONE_CANCELLED, job, 1);
                d.commit();
                return "B";
            }
            d.update("fenced SUCCEEDED", RSql.DONE_SUCCEEDED, job, 1);
            d.update("AI 댓글 INSERT", """
                    insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at, generated_by_job_id)
                    values (?, ?, ?, ?, ?, 'AI 답글', 'ACTIVE', clock_timestamp(), ?)
                    """, UUID.randomUUID(), POST_1, AI, aiRoot, trigger, job);
            d.commit();
            return "C";
        }
    }

    private String deleter(Observations log, UUID trigger, boolean widen) throws Exception {
        TimeUnit.MICROSECONDS.sleep(ThreadLocalRandom.current().nextLong(0, widen ? 20000 : 14000));
        try (RawSession s = session("D(삭제)", log)) {
            s.update("삭제 UPDATE", "update comments set status = 'DELETED', body = null, deleted_at = clock_timestamp() where id = ? and status = 'ACTIVE'", trigger);
            s.commit();
            return "DELETED";
        }
    }

    private Map<String, Integer> phase(String name, boolean widen, Observations summary) throws Exception {
        UUID trigger = triggers(1).get(0);
        Map<String, Integer> dist = new TreeMap<>();
        List<String> failures = new ArrayList<>();
        for (int roundIndex = 0; roundIndex < ROUNDS; roundIndex++) {
            final int round = roundIndex;
            resetJobsAndBudgets();
            UUID job = UUID.randomUUID();
            seedBudget(DAY, 1, 0, 30);
            insertQueuedJob(job, trigger, DAY);
            Observations log = new Observations("X5", true);
            Future<String> c = pool.submit(() -> claimAndDone(log, trigger, job, widen));
            Future<String> d = pool.submit(() -> deleter(log, trigger, widen));
            String cr;
            try {
                cr = c.get(30, TimeUnit.SECONDS);
                d.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                failures.add("라운드 " + round + " 멈춤/예외: " + e);
                continue;
            }
            String status = jdbc.sql("select status from ai_reply_jobs where id = :id").param("id", job).query(String.class).single();
            int attempts = jdbc.sql("select attempt_count from ai_reply_jobs where id = :id").param("id", job).query(Integer.class).single();
            long consumed = jdbc.sql("select consumed_calls from ai_daily_budgets where budget_date_utc = :d").param("d", DAY).query(Long.class).single();
            long aiComments = jdbc.sql("select count(*) from comments where generated_by_job_id = :id").param("id", job).query(Long.class).single();
            String triggerStatus = jdbc.sql("select status from comments where id = :id").param("id", trigger).query(String.class).single();
            String key = switch (cr) {
                case "A" -> status.equals("CANCELLED") && attempts == 0 && consumed == 0 && aiComments == 0 ? "A: 호출 전 취소(소비 0)" : "ANOMALY-A";
                case "B" -> status.equals("CANCELLED") && attempts == 1 && consumed == 1 && aiComments == 0 ? "B: 소비 후 완료에서 취소(소비 1, 소급 취소 아님)" : "ANOMALY-B";
                case "C" -> status.equals("SUCCEEDED") && attempts == 1 && consumed == 1 && aiComments == 1 ? "C: 성공(삭제는 완료 뒤)" : "ANOMALY-C";
                default -> "ANOMALY";
            };
            if (!triggerStatus.equals("DELETED")) {
                key = "ANOMALY-트리거 상태 " + triggerStatus;
            }
            dist.merge(key, 1, Integer::sum);
            if (key.startsWith("ANOMALY")) {
                failures.add("라운드 %d: %s (job=%s attempts=%d consumed=%d ai=%d)".formatted(round, key, status, attempts, consumed, aiComments));
            }
            failures.addAll(auditViolations().stream().map(v -> "라운드 " + round + " " + v).toList());
        }
        dist.forEach((k, v) -> summary.note("%s 분포 %d회: %s".formatted(name, v, k)));
        failures.stream().limit(10).forEach(f -> summary.note(name + " 실패 예: " + f));
        assertThat(failures).as(name + " 이상 상태·멈춤·불변식 위반").isEmpty();
        return dist;
    }

    @Test
    @DisplayName("X5: 삭제 대 claim→완료를 자연 타이밍 200라운드와 지연 삽입 200라운드 — 최종 상태는 A/B/C 뿐, 교착·불변식 위반 없음")
    void cancelWindow() throws Exception {
        Observations summary = new Observations("X5");
        long deadlocksBefore = deadlockCount();
        try (LockWaitSampler sampler = new LockWaitSampler()) {
            phase("자연 타이밍", false, summary);
            phase("지연 삽입(창 확대)", true, summary);
            summary.note("락 대기 표본 중 대기가 관찰된 표본=%d/%d, 최대 동시 대기=%d, 대기 문장=%s".formatted(sampler.samplesWithWait(), sampler.samples(), sampler.maxWaiters(), sampler.waitingStatements()));
        }
        long deadlocks = deadlockCount() - deadlocksBefore;
        summary.note("pg_stat_database.deadlocks 증가=" + deadlocks);
        assertThat(deadlocks).isZero();
    }
}
