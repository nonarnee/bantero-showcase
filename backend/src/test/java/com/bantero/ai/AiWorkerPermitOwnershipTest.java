package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 허가증 소유권(CEO 2026-11-01 #3): 호출 스레드가 시작하기 전에 취소된 작업, 시작 뒤 포기, 호출 예외, 이중 반납에서 허가증이 누락되거나 이중으로 반납되지 않는다.
 * DB 가 필요 없는 단위 시험이다. 제출 거절과 컨텍스트 읽기 실패 경로는 {@link AiWorkerSubmitRejectionTest}·{@link AiWorkerContextFailureTest} 가 다룬다.
 */
class AiWorkerPermitOwnershipTest {

    private static final AiReplyRequest REQUEST = new AiReplyRequest(UUID.randomUUID(), 1, UUID.randomUUID(), UUID.randomUUID(), new AiReplyRequest.PostContext("제목", "본문", false, false), List.of());

    private final AtomicInteger calls = new AtomicInteger();
    private final Semaphore sem = new Semaphore(1);

    private AiReplyWorker.Permit acquire() throws Exception {
        assertThat(sem.tryAcquire()).isTrue();
        return new AiReplyWorker.Permit(sem);
    }

    private AiReplyClient counting(AiReplyResult result) {
        return r -> {
            calls.incrementAndGet();
            return result;
        };
    }

    @Test
    @DisplayName("시작 전에 취소된 FutureTask: call() 이 호출되지 않아도 스케줄러의 abandonIfNotStarted 가 허가증을 한 번만 반납한다")
    void cancelledBeforeStartReleasesOnce() throws Exception {
        AiReplyWorker.Permit permit = acquire();
        AiReplyWorker.CallTask task = new AiReplyWorker.CallTask(counting(new AiReplyResult.Skip()), REQUEST, permit);
        FutureTask<AiReplyResult> future = new FutureTask<>(task);
        future.cancel(true);
        future.run(); // 호출 스레드가 뒤늦게 집어도 취소된 FutureTask 는 call() 을 부르지 않는다
        assertThat(calls.get()).isZero();
        assertThat(sem.availablePermits()).as("call() 이 안 불려 아직 반납 전").isZero();

        task.abandonIfNotStarted();
        assertThat(sem.availablePermits()).isEqualTo(1);
        task.abandonIfNotStarted();
        permit.release();
        assertThat(sem.availablePermits()).as("이중 반납 없음").isEqualTo(1);
    }

    @Test
    @DisplayName("포기된 뒤 뒤늦게 call() 이 불려도 모델을 호출하지 않고 허가증을 또 반납하지 않는다")
    void callAfterAbandonDoesNothing() throws Exception {
        AiReplyWorker.Permit permit = acquire();
        AiReplyWorker.CallTask task = new AiReplyWorker.CallTask(counting(new AiReplyResult.Skip()), REQUEST, permit);
        task.abandonIfNotStarted();
        assertThat(sem.availablePermits()).isEqualTo(1);
        assertThat(task.call()).isNull();
        assertThat(calls.get()).isZero();
        assertThat(sem.availablePermits()).isEqualTo(1);
    }

    @Test
    @DisplayName("이미 시작한 호출은 abandonIfNotStarted 로 허가증을 앞당겨 반납하지 않는다 — 호출 스레드가 끝날 때 반납한다(허가증 수 = 실제 점유 스레드 수)")
    void startedCallKeepsPermitUntilItEnds() throws Exception {
        AiReplyWorker.Permit permit = acquire();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        AiReplyWorker.CallTask task = new AiReplyWorker.CallTask(r -> {
            entered.countDown();
            gate.await();
            return new AiReplyResult.Skip();
        }, REQUEST, permit);
        Thread t = new Thread(() -> {
            try {
                task.call();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        task.abandonIfNotStarted();
        assertThat(sem.availablePermits()).as("실행 중에는 반납되지 않는다").isZero();
        gate.countDown();
        t.join(5000);
        assertThat(sem.availablePermits()).isEqualTo(1);
    }

    @Test
    @DisplayName("호출이 예외로 끝나도(finally) 허가증은 반납된다")
    void releasedWhenClientThrows() throws Exception {
        AiReplyWorker.Permit permit = acquire();
        AiReplyWorker.CallTask task = new AiReplyWorker.CallTask(r -> {
            throw new IllegalStateException("호출 실패");
        }, REQUEST, permit);
        FutureTask<AiReplyResult> future = new FutureTask<>(task);
        future.run();
        assertThatThrownBy(() -> future.get(1, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
        assertThat(sem.availablePermits()).isEqualTo(1);
    }
}
