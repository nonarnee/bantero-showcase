package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 호출 실행(계약 §4.1): 논리적 timeout, 늦은 결과, 허가증(K=2) 보존, 호출 중 DB 비점유(RT-50), 단일 claim, 인터럽트.
 * 호출 timeout 은 1초. 호출을 막는 시험은 시험 끝에서 반드시 래치를 풀어 호출 스레드가 남지 않게 한다.
 */
class AiWorkerCallTest extends AiWorkerTestBase {

    private final CountDownLatch gate = new CountDownLatch(1);

    @AfterEach
    void openGate() throws Exception {
        gate.countDown();
        awaitPermits(2);
    }

    private void awaitPermits(int expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (worker.availablePermits() != expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(worker.availablePermits()).isEqualTo(expected);
    }

    /** 인터럽트를 무시하고 gate 가 열릴 때까지 막히는 호출(실제 소켓 읽기처럼 취소가 듣지 않는 경우의 모사). */
    private AiReplyResult stuck(AiReplyRequest r, CountDownLatch entered) {
        entered.countDown();
        boolean interrupted = false;
        while (gate.getCount() > 0) {
            try {
                gate.await();
            } catch (InterruptedException e) {
                interrupted = true; // 인터럽트를 무시하고 계속 기다린다
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return ScriptedClient.defaultReply(r);
    }

    @Test
    @DisplayName("논리적 timeout: 호출이 끝나지 않아도 Transient 로 처리하고, 호출 스레드가 끝날 때까지 허가증은 반납되지 않으며, 늦은 결과는 DB 에 아무것도 쓰지 않는다")
    void logicalTimeoutThenLateResultIsDiscarded() throws Exception {
        Trigger t = trigger();
        CountDownLatch entered = new CountDownLatch(1);
        client.script = r -> stuck(r, entered);
        long start = System.nanoTime();
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("timeout 1초 근처에서 포기").isBetween(Duration.ofMillis(900), Duration.ofSeconds(5));
        assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
        var row = job(t.jobId());
        assertThat(row.get("status")).as("첫 시도의 timeout 은 Transient 재시도").isEqualTo("QUEUED");
        assertThat(row.get("attempt_count")).isEqualTo(1);
        assertThat(worker.availablePermits()).as("호출 스레드가 아직 살아 있다").isEqualTo(1);

        gate.countDown(); // 늦게 결과가 도착한다
        awaitPermits(2);
        assertThat(aiCommentsOf(t.jobId())).as("늦은 결과로 댓글이 생기지 않는다").isZero();
        var after = job(t.jobId());
        assertThat(after.get("status")).isEqualTo("QUEUED");
        assertThat(after.get("updated_at")).isEqualTo(row.get("updated_at"));
    }

    @Test
    @DisplayName("RT-54: 두 번째 시도의 timeout 은 FAILED(TRANSIENT_ERROR) 이고 슬롯은 시도마다 소비된다")
    void secondTimeoutFails() throws Exception {
        Trigger t = trigger();
        client.script = r -> {
            try {
                new CountDownLatch(1).await(); // 인터럽트에 반응하는 호출: 취소가 실제로 호출을 끊는다
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ScriptedClient.defaultReply(r);
        };
        worker.runOnce();
        clock.set(T0.plusSeconds(30));
        worker.runOnce();
        assertThat(job(t.jobId()).get("failure_code")).isEqualTo("TRANSIENT_ERROR");
        assertThat(budget(day(T0))).containsExactly(0, 2);
        awaitPermits(2);
    }

    @Test
    @DisplayName("RT-50: 모델 호출 중에는 idle in transaction 세션이 없다(러너·claim·완료가 호출 동안 트랜잭션을 열어 두지 않는다)")
    void noOpenTransactionDuringCall() throws Exception {
        trigger();
        AtomicLong idleInTx = new AtomicLong(-1);
        client.script = r -> {
            idleInTx.set(count("select count(*) from pg_stat_activity where datname = current_database() and state like 'idle in transaction%' and pid <> pg_backend_pid()"));
            return ScriptedClient.defaultReply(r);
        };
        worker.runOnce();
        assertThat(idleInTx.get()).isZero();
    }

    @Test
    @DisplayName("허가증: 끝나지 않는 호출 스레드가 K=2 개면 새 claim 을 하지 않는다(NO_PERMIT, 예산·작업 불변). 스레드가 끝나면 재개한다")
    void noClaimWithoutPermit() throws Exception {
        Trigger a = trigger();
        Trigger b = trigger();
        Trigger c = trigger();
        CountDownLatch entered = new CountDownLatch(2);
        client.script = r -> stuck(r, entered);
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.availablePermits()).isZero();
        int[] before = budget(day(T0));
        List<String> statuses = new ArrayList<>();
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.NO_PERMIT);
        assertThat(budget(day(T0))).as("claim 이 없었으니 예산도 그대로").containsExactly(before[0], before[1]);
        assertThat(count("select count(*) from ai_reply_jobs where status = 'QUEUED' and attempt_count = 0")).isEqualTo(1);

        gate.countDown();
        awaitPermits(2);
        assertThat(worker.runOnce()).isEqualTo(AiReplyWorker.RunResult.PROCESSED);
        assertThat(count("select count(*) from ai_reply_jobs where status = 'SUCCEEDED'")).isEqualTo(1);
        statuses.add(status(a.jobId()));
        statuses.add(status(b.jobId()));
        statuses.add(status(c.jobId()));
        assertThat(statuses).containsExactlyInAnyOrder("QUEUED", "QUEUED", "SUCCEEDED");
    }

    @Test
    @DisplayName("한 번의 runOnce 는 모델 호출로 이어지는 claim 을 최대 1건만 한다(앞 작업이 처리되는 동안 뒤 작업의 lease 가 소모되지 않는다)")
    void singleClaimPerRun() throws Exception {
        trigger();
        trigger();
        trigger();
        worker.runOnce();
        assertThat(count("select count(*) from ai_reply_jobs where status = 'SUCCEEDED'")).isEqualTo(1);
        assertThat(count("select count(*) from ai_reply_jobs where status = 'QUEUED' and attempt_count = 0")).isEqualTo(2);
        assertThat(client.calls).hasSize(1);
    }

    @Test
    @DisplayName("대기 중 인터럽트(종료): INTERRUPTED 를 돌려주고 DB 에 쓰지 않으며(RUNNING 유지, lease 복구에 맡김) 인터럽트 플래그를 복원하고 호출은 취소된다")
    void interruptWhileWaiting() throws Exception {
        Trigger t = trigger();
        CountDownLatch entered = new CountDownLatch(1);
        client.script = r -> {
            entered.countDown();
            try {
                gate.await(); // 인터럽트에 반응
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ScriptedClient.defaultReply(r);
        };
        AtomicBoolean flagRestored = new AtomicBoolean();
        var result = new java.util.concurrent.atomic.AtomicReference<AiReplyWorker.RunResult>();
        Thread runner = new Thread(() -> {
            result.set(worker.runOnce());
            flagRestored.set(Thread.currentThread().isInterrupted());
        }, "interrupt-test-runner");
        runner.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        runner.interrupt();
        runner.join(5000);
        assertThat(runner.isAlive()).isFalse();
        assertThat(result.get()).isEqualTo(AiReplyWorker.RunResult.INTERRUPTED);
        assertThat(flagRestored.get()).isTrue();
        var row = job(t.jobId());
        assertThat(row.get("status")).isEqualTo("RUNNING");
        assertThat(row.get("attempt_count")).isEqualTo(1);
        assertThat(aiCommentsOf(t.jobId())).isZero();
        awaitPermits(2);
    }
}
