package com.bantero.ai;

import java.time.Clock;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ③-a 워커 구성. 전용 스케줄러(스레드 1개)가 {@link AiReplyWorker#runOnce} 를 {@code fixedDelay} 로 부른다 — 다른 {@code @Scheduled} 와 스레드를 공유하지 않는다.
 * 시험은 {@code bantero.ai.worker.auto-poll=false} 로 폴링을 끄고 {@code runOnce()} 를 직접 부른다.
 */
@Configuration
public class AiWorkerConfig {

    private static final Logger log = LoggerFactory.getLogger(AiWorkerConfig.class);

    @Bean
    @Lazy(false)
    AiWorkerSettings aiWorkerSettings(Environment env) {
        return AiWorkerSettings.from(env);
    }

    @Bean
    @Lazy(false)
    CircuitSettings circuitSettings(Environment env) {
        return CircuitSettings.from(env);
    }

    /** F4 1단계 가드. half-open 연결 점검은 읽기 전용 트랜잭션에서 문장 타임아웃 2초로 {@code select 1} 을 실행한다. */
    @Bean
    ClaimFailureGuard claimFailureGuard(CircuitSettings circuit, Clock clock, AiWorkerRepository repo, PlatformTransactionManager tm) {
        TransactionTemplate readOnly = new TransactionTemplate(tm);
        readOnly.setReadOnly(true);
        return new ClaimFailureGuard(circuit, clock, () -> readOnly.executeWithoutResult(s -> repo.ping()),
                () -> ThreadLocalRandom.current().nextDouble(-1.0, 1.0));
    }

    @Bean
    @Lazy(false)
    ClaimFailureRecordSettings claimFailureRecordSettings(Environment env) {
        return ClaimFailureRecordSettings.from(env);
    }

    @Bean
    ClaimFailureRecorder claimFailureRecorder(AiWorkerRepository repo, PlatformTransactionManager tm, Clock clock,
                                              ClaimFailureRecordSettings settings, ClaimFailureGuard guard) {
        return new ClaimFailureRecorder(repo, tm, clock, settings, guard);
    }

    @Bean
    AiReplyClient aiReplyClient(AiWorkerSettings settings) {
        return new StubAiReplyClient(settings);
    }

    /**
     * 호출용 executor: 코어=최대=K, 큐 없음(SynchronousQueue), 데몬 스레드. 허가증이 K 장이라 제출은 K 를 넘지 않는다.
     * 호출 스레드가 허가증을 반납한 직후 아직 큐를 폴링하기 전의 아주 짧은 틈에 제출이 겹치면 거절되므로, 거절 처리기가 1초까지만 기다렸다가 거절한다(AbortPolicy 와 같은 예외).
     */
    @Bean(destroyMethod = "shutdownNow")
    ThreadPoolExecutor aiCallExecutor(AiWorkerSettings settings) {
        return newCallExecutor(settings.callThreads());
    }

    /** 시험이 실제 거절 처리기를 그대로 쓰도록 분리했다(허가증 수보다 적은 스레드로 제출 거절 경로를 재현). */
    static ThreadPoolExecutor newCallExecutor(int threads) {
        AtomicInteger seq = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "ai-call-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    try {
                        if (ex.isShutdown() || !ex.getQueue().offer(r, 1, TimeUnit.SECONDS)) {
                            throw new RejectedExecutionException("호출 스레드가 모두 사용 중이에요.");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RejectedExecutionException("제출 대기 중 인터럽트", e);
                    }
                });
    }

    /** mode≠off, worker.enabled=true, auto-poll=true 일 때만 스케줄러를 만든다. 종료 시 새 claim 을 막고 대기 중인 호출을 인터럽트한다(DB 에 쓰지 않음). */
    @Bean
    @ConditionalOnProperty(name = "bantero.ai.worker.enabled", havingValue = "true")
    SmartLifecycle aiWorkerPoller(AiSettings ai, AiWorkerSettings settings, AiReplyWorker worker,
                                  @Value("${bantero.ai.worker.auto-poll:true}") boolean autoPoll) {
        return new SmartLifecycle() {
            private ThreadPoolTaskScheduler scheduler;

            @Override
            public void start() {
                if (!autoPoll || !ai.scheduling()) {
                    return;
                }
                scheduler = new ThreadPoolTaskScheduler();
                scheduler.setPoolSize(1);
                scheduler.setThreadNamePrefix("ai-worker-");
                scheduler.setWaitForTasksToCompleteOnShutdown(false);
                scheduler.initialize();
                scheduler.scheduleWithFixedDelay(this::poll, java.time.Duration.ofMillis(settings.pollIntervalMs()));
            }

            private void poll() {
                try {
                    worker.runOnce();
                } catch (Throwable t) { // 스케줄러 스레드가 죽지 않게 최상단에서 잡는다. 클래스명만 남긴다(본문·메시지 금지).
                    log.error("AI 워커 폴링 실패: exception={}", t.getClass().getSimpleName());
                }
            }

            @Override
            public void stop() {
                worker.stop();
                if (scheduler != null) {
                    scheduler.shutdown();
                    scheduler = null;
                }
            }

            @Override
            public boolean isRunning() {
                return scheduler != null;
            }
        };
    }
}
