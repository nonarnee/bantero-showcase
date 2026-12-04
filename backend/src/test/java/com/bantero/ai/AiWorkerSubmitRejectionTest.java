package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;

/**
 * 제출 거절 경로(CEO 2026-11-01 #3·#4). 허가증은 2장인데 호출 executor 는 스레드 1개라, 끝나지 않는 호출이 스레드를 쥔 동안 두 번째 제출이 실제 거절 처리기(1초 대기 뒤 거절)에서 거절된다.
 * 이 경로에서 허가증은 러너가 반납하고, 작업은 RUNNING 으로 남아 호출이 없었는데도 슬롯이 이미 소비된 상태이며, lease 가 만료되면 복구가 새 슬롯을 한 칸 더 소비해 다시 시도한다.
 */
@TestPropertySource(properties = "bantero.ai.call-threads=2")
@Import({AiWorkerTestBase.TestBeans.class, AiWorkerSubmitRejectionTest.OneThreadExecutor.class})
class AiWorkerSubmitRejectionTest extends AiWorkerTestBase {

    @TestConfiguration
    static class OneThreadExecutor {
        @Bean(destroyMethod = "shutdownNow")
        @Primary
        ThreadPoolExecutor oneThreadCallExecutor() {
            return AiWorkerConfig.newCallExecutor(1);
        }
    }

    private final CountDownLatch gate = new CountDownLatch(1);

    @AfterEach
    void openGate() throws Exception {
        gate.countDown();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (worker.availablePermits() != 2 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("제출이 거절되면 허가증은 러너가 반납하고(누락·이중 없음), 작업은 RUNNING 으로 남아 슬롯은 소비된 상태이며, lease 만료 뒤 복구가 새 슬롯으로 다시 시도해 완료한다")
    void rejectedSubmissionLeavesRunningAndRecovers() throws Exception {
        Trigger a = trigger();
        Trigger b = trigger();
        CountDownLatch entered = new CountDownLatch(1);
        client.script = r -> {
            entered.countDown();
            boolean interrupted = false;
            while (gate.getCount() > 0) { // 인터럽트를 무시하고 스레드를 쥔다
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return ScriptedClient.defaultReply(r);
        };
        worker.runOnce(); // 첫 작업: 호출이 끝나지 않아 논리적 timeout → Transient(QUEUED). 호출 스레드는 executor 의 유일한 스레드를 계속 쥔다
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.availablePermits()).isEqualTo(1);
        int callsBefore = client.calls.size();

        long start = System.nanoTime();
        worker.runOnce(); // 두 번째 작업: 허가증은 있으나 호출 스레드가 없어 제출이 1초 뒤 거절된다
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("거절 처리기가 1초까지 기다린 뒤 거절").isGreaterThanOrEqualTo(Duration.ofMillis(900));

        assertThat(client.calls).as("호출은 수행되지 않았다").hasSize(callsBefore);
        assertThat(worker.availablePermits()).as("거절된 제출의 허가증은 러너가 반납").isEqualTo(1);
        Trigger rejected = status(a.jobId()).equals("RUNNING") ? a : b;
        assertThat(status(rejected.jobId())).isEqualTo("RUNNING");
        assertThat(attempt(rejected.jobId())).isEqualTo(1);
        assertThat(aiCommentsOf(rejected.jobId())).isZero();
        assertThat(budget(day(T0))).as("호출이 없었는데도 두 작업의 슬롯이 이미 소비됨(한계)").containsExactly(0, 2);

        // 호출 스레드가 끝나고 lease 가 만료되면 복구가 새 슬롯을 소비해 다시 시도한다.
        gate.countDown();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (worker.availablePermits() != 2 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(worker.availablePermits()).isEqualTo(2);
        clock.set(T0.plusSeconds(91));
        client.script = ScriptedClient::defaultReply;
        worker.runOnce();
        assertThat(status(rejected.jobId())).isEqualTo("SUCCEEDED");
        assertThat(attempt(rejected.jobId())).isEqualTo(2);
        assertThat(budget(day(T0))).as("복구가 새 슬롯 한 칸을 더 소비(총 3칸)").containsExactly(0, 3);
    }
}
