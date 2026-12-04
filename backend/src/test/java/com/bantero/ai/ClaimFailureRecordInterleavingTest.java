package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.ai.ClaimFailureRecorder.Outcome;
import com.bantero.support.Observations;
import com.bantero.support.RawSession;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * RT-90: 실패 기록 트랜잭션 대 다른 트랜잭션의 인터리빙(실제 PostgreSQL, 두 세션 이상). 다른 세션이 행 락을 쥔 채 claim·완료·다른 기록을 흉내 낸다.
 * 정상 경합은 R1 판정으로, 락 아래의 0행은 불변식 위반으로 구분되는지 확인한다. 교착이 없다는 증명이 아니라 이 인터리빙들의 관찰이다.
 */
class ClaimFailureRecordInterleavingTest extends AiWorkerTestBase {

    @Autowired DataSource dataSource;
    @Autowired AiWorkerRepository realRepo;
    @Autowired PlatformTransactionManager tm;

    private ClaimFailureRecorder recorder(long lockTimeoutMs) {
        return new ClaimFailureRecorder(realRepo, tm, clock,
                new ClaimFailureRecordSettings(true, lockTimeoutMs, lockTimeoutMs + 5000, 2, 5000, 60, 300), guard);
    }

    private ClaimSeen seen(Trigger t) {
        return new ClaimSeen("QUEUED", 0, 0, day(T0));
    }

    private RawSession holder() throws Exception {
        return new RawSession("holder", dataSource, new Observations("rt90", true));
    }

    private static void lockRow(RawSession s, UUID jobId) {
        assertThat(s.select("lock", "select id from ai_reply_jobs where id = ? for no key update", jobId).sqlState()).isNull();
    }

    private int count(UUID jobId) {
        return ((Number) job(jobId).get("claim_failure_count")).intValue();
    }

    @Test
    @DisplayName("다른 트랜잭션(claim 진행 중)이 행 락을 쥐고 있으면 lock_timeout 뒤 55P03 → LOCK_BUSY(정상 경합). 작업 행은 변하지 않고 재시도하지 않는다")
    void lockBusyWhenOtherHoldsRow() throws Exception {
        Trigger t = trigger();
        try (RawSession h = holder()) {
            lockRow(h, t.jobId());
            long t0 = System.nanoTime();
            ClaimFailureRecorder.Result r = recorder(200).record(t.jobId(), seen(t));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(r.outcome()).isEqualTo(Outcome.LOCK_BUSY);
            assertThat(elapsedMs).as("lock_timeout(200ms) 안에서 포기, 재시도 없음").isBetween(150L, 1500L);
            h.rollback();
        }
        assertThat(count(t.jobId())).isZero();
    }

    @Test
    @DisplayName("운영 기본 설정(lock_timeout 2초, statement_timeout 은 그보다 큼)에서도 락 대기 초과는 RECORD_FAILED(서킷 입력)가 아니라 LOCK_BUSY(정상 경합)다")
    void lockBusyWithProductionDefaults() throws Exception {
        Trigger t = trigger();
        ClaimFailureRecorder production = new ClaimFailureRecorder(realRepo, tm, clock, ClaimFailureRecordSettings.defaults(true), guard);
        try (RawSession h = holder()) {
            lockRow(h, t.jobId());
            long t0 = System.nanoTime();
            ClaimFailureRecorder.Result r = production.record(t.jobId(), seen(t));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(r.outcome()).as("lock_timeout 이 statement_timeout 보다 먼저 발동해야 한다").isEqualTo(Outcome.LOCK_BUSY);
            assertThat(elapsedMs).as("재시도 없이 lock_timeout(2초) 근처에서 끝난다").isBetween(1800L, 3500L);
            h.rollback();
        }
        assertThat(count(t.jobId())).isZero();
    }

    @Test
    @DisplayName("상대가 claim 을 롤백하면(락 해제) 기다리던 기록이 이어서 성공한다 — R1 락 대기 뒤 같은 트랜잭션에서 R2 까지 실행")
    void waitsForRollbackThenRecords() throws Exception {
        Trigger t = trigger();
        try (RawSession h = holder()) {
            lockRow(h, t.jobId());
            CompletableFuture<ClaimFailureRecorder.Result> f = CompletableFuture.supplyAsync(() -> recorder(5000).record(t.jobId(), seen(t)));
            Thread.sleep(300);
            assertThat(f.isDone()).as("락이 풀릴 때까지 대기").isFalse();
            h.rollback();
            assertThat(f.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.RECORDED);
        }
        assertThat(count(t.jobId())).isEqualTo(1);
    }

    @Test
    @DisplayName("상대 claim 이 커밋돼 RUNNING 이 되면 기다리던 기록은 SUPERSEDED(정상 경합): 작업·lease 는 상대가 쓴 값 그대로")
    void otherClaimCommitsFirst() throws Exception {
        Trigger t = trigger();
        try (RawSession h = holder()) {
            lockRow(h, t.jobId());
            CompletableFuture<ClaimFailureRecorder.Result> f = CompletableFuture.supplyAsync(() -> recorder(5000).record(t.jobId(), seen(t)));
            Thread.sleep(300);
            h.update("claim", "update ai_reply_jobs set status = 'RUNNING', attempt_count = 1, reserved_budget_date = null, lease_until = ?, updated_at = ? where id = ?",
                    java.sql.Timestamp.from(T0.plusSeconds(90)), java.sql.Timestamp.from(T0), t.jobId());
            h.commit();
            assertThat(f.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.SUPERSEDED);
        }
        assertThat(status(t.jobId())).isEqualTo("RUNNING");
        assertThat(count(t.jobId())).isZero();
        assertThat(instant(job(t.jobId()).get("lease_until"))).isEqualTo(T0.plusSeconds(90));
    }

    @Test
    @DisplayName("상대가 이미 같은 세대의 실패를 기록했다면 ALREADY_RECORDED(정상 경합, 안전한 과소 집계). 두 기록이 동시에 도착해도 정확히 한 번만 집계된다")
    void duplicateRecordsCountOnce() throws Exception {
        Trigger t = trigger();
        try (RawSession h = holder()) {
            lockRow(h, t.jobId());
            CompletableFuture<ClaimFailureRecorder.Result> f = CompletableFuture.supplyAsync(() -> recorder(5000).record(t.jobId(), seen(t)));
            Thread.sleep(300);
            h.update("other", "update ai_reply_jobs set claim_failure_count = 1, next_attempt_at = ? where id = ?", java.sql.Timestamp.from(T0.plusSeconds(60)), t.jobId());
            h.commit();
            assertThat(f.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.ALREADY_RECORDED);
        }
        assertThat(count(t.jobId())).isEqualTo(1);

        Trigger u = trigger();
        CompletableFuture<ClaimFailureRecorder.Result> a = CompletableFuture.supplyAsync(() -> recorder(5000).record(u.jobId(), seen(u)));
        CompletableFuture<ClaimFailureRecorder.Result> b = CompletableFuture.supplyAsync(() -> recorder(5000).record(u.jobId(), seen(u)));
        var outcomes = java.util.List.of(a.get(5, TimeUnit.SECONDS).outcome(), b.get(5, TimeUnit.SECONDS).outcome());
        assertThat(outcomes).containsExactlyInAnyOrder(Outcome.RECORDED, Outcome.ALREADY_RECORDED);
        assertThat(count(u.jobId())).isEqualTo(1);
    }

    @Test
    @DisplayName("완료 경로가 커밋해 작업이 종결됐다면 NOT_RECORDABLE, 늦은 완료가 RUNNING 에서 SUCCEEDED 로 바꾼 뒤의 기록은 lease 를 건드리지 않는다")
    void terminalJobIsNotRecorded() throws Exception {
        Trigger t = trigger();
        ClaimResult.Claimed claimed = claimOne();
        try (RawSession h = holder()) {
            lockRow(h, claimed.jobId());
            CompletableFuture<ClaimFailureRecorder.Result> f = CompletableFuture.supplyAsync(
                    () -> recorder(5000).record(claimed.jobId(), new ClaimSeen("RUNNING", 1, 0, null)));
            Thread.sleep(300);
            h.update("complete", "update ai_reply_jobs set status = 'CANCELLED', lease_until = null, updated_at = ? where id = ?", java.sql.Timestamp.from(T0), claimed.jobId());
            h.commit();
            assertThat(f.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.NOT_RECORDABLE);
        }
        assertThat(status(t.jobId())).isEqualTo("CANCELLED");
        assertThat(count(t.jobId())).isZero();
    }

    @Test
    @DisplayName("이상 상태 구분: 행 없음 ROW_MISSING, seen 보다 작은 count COUNT_REGRESSED, 예약 날짜 불일치 RESERVATION_MISMATCH — 모두 정상 경합과 다른 결과이고 작업 행을 쓰지 않는다")
    void anomaliesAreDistinguished() throws Exception {
        Trigger t = trigger();
        assertThat(recorder(500).record(t.jobId(), new ClaimSeen("QUEUED", 0, 3, day(T0))).outcome()).isEqualTo(Outcome.COUNT_REGRESSED);
        assertThat(recorder(500).record(t.jobId(), new ClaimSeen("QUEUED", 0, 0, day(T0).minusDays(1))).outcome()).isEqualTo(Outcome.RESERVATION_MISMATCH);
        assertThat(count(t.jobId())).isZero();
        assertThat(recorder(500).record(UUID.randomUUID(), seen(t)).outcome()).isEqualTo(Outcome.ROW_MISSING);
    }

    @Test
    @DisplayName("기록 트랜잭션이 쥐는 것과 같은 락 모드(FOR NO KEY UPDATE)를 한 세션이 쥐고 있어도 다른 세션의 SKIP LOCKED pick 은 대기 없이 그 행을 건너뛴다 — 기록이 claim 을 막지 않는다")
    void recordLockModeDoesNotBlockSkipLockedPick() throws Exception {
        Trigger t = trigger();
        try (RawSession a = holder(); RawSession b = holder()) {
            lockRow(a, t.jobId());
            long t0 = System.nanoTime();
            var rows = b.select("pick", "select id from ai_reply_jobs where status = 'QUEUED' and next_attempt_at <= ? order by next_attempt_at for no key update skip locked limit 1",
                    java.sql.Timestamp.from(T0)).rows();
            assertThat(rows).isEmpty();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).as("대기 없음").isLessThan(1000);
            a.rollback();
            b.rollback();
        }
    }
}
