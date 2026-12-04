package com.bantero.ai;

import com.bantero.ai.AiWorkerRepository.ContextRow;
import com.bantero.ai.AiWorkerRepository.TargetRow;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 비트랜잭션 러너(계약 §4, §4.1). DB 를 읽고 쓰는 스레드는 이 러너를 부르는 스케줄러 스레드 하나뿐이다. 모델 호출만 별도 호출 스레드(상한 K)에서 한다.
 *
 * <p><b>논리적 timeout 은 실제 호출 중단을 보장하지 않는다.</b> 호출 스레드는 결과를 반환만 하고 DB 에 접근하지 않으므로 늦게 도착한 결과는 버려지며,
 * 완료의 DB fencing 이 두 번째 방어선이다. 허가증(Semaphore K)을 claim 전에 잡고(claim 이 슬롯을 소비하므로) 호출 스레드가 실제로 끝날 때 반납한다.
 * 끝나지 않는 호출 스레드가 K 개 쌓이면 새 claim 을 하지 않는다. ③-a 는 local 검증 범위이며 운영 사용을 승인하지 않았다. F4 1단계(③-c)는 claim 예외 분류·로그·서킷만 넣었고 poison 재선택 방지(backoff)는 2단계다.
 */
@Component
public class AiReplyWorker {

    public enum RunResult { DISABLED, STOPPING, NO_PERMIT, IDLE, PROCESSED, INTERRUPTED, CIRCUIT_OPEN, CLAIM_FAILED }

    private static final Logger log = LoggerFactory.getLogger(AiReplyWorker.class);
    private static final int MAX_CLAIMS_PER_RUN = 50;
    private static final int CONTEXT_LIMIT = 10;

    private final AiSettings ai;
    private final AiWorkerSettings worker;
    private final AiJobClaimer claimer;
    private final ClaimFailureGuard guard;
    private final ClaimFailureRecorder recorder;
    private final AiJobCompleter completer;
    private final AiWorkerRepository repo;
    private final AiReplyClient client;
    private final ThreadPoolExecutor callExecutor;
    private final Clock clock;
    private final TransactionTemplate readOnly;
    private final Semaphore permits;
    private volatile boolean stopping;

    public AiReplyWorker(AiSettings ai, AiWorkerSettings worker, AiJobClaimer claimer, ClaimFailureGuard guard, ClaimFailureRecorder recorder, AiJobCompleter completer, AiWorkerRepository repo,
                         AiReplyClient client, ThreadPoolExecutor aiCallExecutor, Clock clock, PlatformTransactionManager tm) {
        this.ai = ai;
        this.worker = worker;
        this.claimer = claimer;
        this.guard = guard;
        this.recorder = recorder;
        this.completer = completer;
        this.repo = repo;
        this.client = client;
        this.callExecutor = aiCallExecutor;
        this.clock = clock;
        this.readOnly = new TransactionTemplate(tm);
        this.readOnly.setReadOnly(true);
        this.permits = new Semaphore(worker.callThreads());
    }

    /** 새 claim 을 막는다(종료 시). 대기 중 호출은 스케줄러 스레드 인터럽트로 취소되고 DB 에는 쓰지 않는다. */
    public void stop() {
        stopping = true;
    }

    /** 시험·진단용: 아직 호출 스레드가 쥐지 않은 허가증 수. */
    public int availablePermits() {
        return permits.availablePermits();
    }

    /** 폴링 한 번. 스케줄러가 부르고 시험은 직접 부른다. 한 번에 모델 호출로 이어지는 claim 은 최대 1건이다. */
    public RunResult runOnce() {
        if (!ai.scheduling() || !ai.workerEnabled()) {
            return RunResult.DISABLED;
        }
        if (stopping) {
            return RunResult.STOPPING;
        }
        if (guard.beforeClaim() == ClaimFailureGuard.Gate.BLOCKED) { // F4 1단계: 서킷이 열려 있으면 claim 하지 않는다(이미 호출 중인 작업의 완료는 막지 않는다)
            return RunResult.CIRCUIT_OPEN;
        }
        if (!permits.tryAcquire()) {
            log.error("호출 스레드 허가증이 없어 claim 하지 않아요(끝나지 않은 호출 스레드 {}개 이상, 복구는 재시작).", worker.callThreads());
            return RunResult.NO_PERMIT;
        }
        Permit permit = new Permit(permits);
        boolean handedOff = false;
        try {
            for (int i = 0; i < MAX_CLAIMS_PER_RUN; i++) {
                ClaimResult claimed;
                try {
                    claimed = claimer.claim();
                } catch (ClaimFailure failure) { // 서킷 입력은 claim 예외만이다. 모델 호출·완료 경로의 예외는 여기로 오지 않는다.
                    recorder.handle(failure); // 분류·로그·서킷(가드) + 귀속 가능한 작업별 실패 기록(F4 2단계, 설정으로 끌 수 있다)
                    return RunResult.CLAIM_FAILED;
                }
                guard.onClaimSuccess();
                if (claimed instanceof ClaimResult.Empty) {
                    return RunResult.IDLE;
                }
                if (claimed instanceof ClaimResult.Claimed job) {
                    Handoff h = process(job, permit);
                    handedOff = h.handedOff();
                    return h.interrupted() ? RunResult.INTERRUPTED : RunResult.PROCESSED;
                }
                // Cleaned / Cancelled / BudgetLimited: 호출 없이 끝났으니 같은 허가증으로 다음 후보를 본다(정상 작업이 굶지 않게)
            }
            return RunResult.PROCESSED;
        } finally {
            if (!handedOff) {
                permit.release();
            }
        }
    }

    private record Handoff(boolean handedOff, boolean interrupted) {}

    private Handoff process(ClaimResult.Claimed job, Permit permit) {
        Loaded loaded;
        try {
            loaded = readOnly.execute(s -> {
                Optional<TargetRow> target = repo.readTarget(job.triggerCommentId());
                boolean callable = target.isPresent() && target.get().triggerActive() && target.get().inputsValid();
                return new Loaded(target.orElse(null), callable ? repo.readContext(job.triggerCommentId(), CONTEXT_LIMIT) : List.of());
            });
        } catch (RuntimeException e) { // 읽기 예외는 일시 장애로 본다(아래 "행 없음"·"입력 누락"은 불변식 위반이라 즉시 닫는다)
            log.error("컨텍스트 읽기 실패(RUNNING 유지, lease 복구에 맡김): jobId={} attempt={} exception={}", job.jobId(), job.attempt(), e.getClass().getSimpleName());
            return new Handoff(false, false);
        }
        TargetRow target = loaded.target();
        if (target == null) { // 트리거 행이 없다: 있을 수 없는 상태(claim 이 방금 읽었다)
            return closeWithoutCall(job, "FAILED", "UNEXPECTED", "TRIGGER_MISSING");
        }
        if (!target.triggerActive()) { // 호출 전 취소(P1 최선 노력: 읽은 뒤의 삭제는 완료의 #17 이 처리한다). 소비된 슬롯은 환불하지 않는다.
            return closeWithoutCall(job, "CANCELLED", null, "TRIGGER_DELETED");
        }
        if (!target.inputsValid()) { // 트리거는 ACTIVE 인데 부모나 게시글이 없다/유효하지 않다: 호출할 수 없다
            return closeWithoutCall(job, "FAILED", "UNEXPECTED", "INPUT_MISSING");
        }
        AiReplyRequest request = AiRequestAssembler.assemble(job.jobId(), job.attempt(), job.triggerCommentId(), target, loaded.recent());
        List<UUID> contextIds = request.includedCommentIds(); // 실제로 프롬프트에 포함된 댓글 id 만(조회한 전체가 아니다)

        CallTask task = new CallTask(client, request, permit);
        Future<AiReplyResult> future;
        try {
            future = callExecutor.submit(task);
        } catch (RejectedExecutionException e) {
            log.error("호출 스레드에 제출하지 못했어요(RUNNING 유지, lease 복구에 맡김): jobId={} attempt={}", job.jobId(), job.attempt());
            return new Handoff(false, false);
        }

        AiReplyResult result;
        boolean unexpected = false;
        try {
            result = future.get(worker.callTimeoutMs(), TimeUnit.MILLISECONDS); // 논리적 timeout (System.nanoTime 기준)
        } catch (TimeoutException e) {
            cancel(future, task);
            log.warn("모델 호출 논리적 timeout: jobId={} attempt={} (호출 중단은 보장되지 않음)", job.jobId(), job.attempt());
            result = new AiReplyResult.Transient("TIMEOUT");
        } catch (InterruptedException e) { // 종료·취소 과정의 인터럽트는 UNEXPECTED 와 구분한다: DB 에 쓰지 않고 RUNNING 을 둔다
            cancel(future, task);
            Thread.currentThread().interrupt();
            log.info("대기 중 인터럽트로 중단(RUNNING 유지, lease 복구에 맡김): jobId={} attempt={}", job.jobId(), job.attempt());
            return new Handoff(true, true);
        } catch (CancellationException e) {
            task.abandonIfNotStarted();
            log.info("호출이 취소됨(RUNNING 유지, lease 복구에 맡김): jobId={} attempt={}", job.jobId(), job.attempt());
            return new Handoff(true, true);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof InterruptedException) {
                log.info("호출 스레드가 인터럽트됨(RUNNING 유지, lease 복구에 맡김): jobId={} attempt={}", job.jobId(), job.attempt());
                return new Handoff(true, true);
            }
            log.error("모델 호출 예외: jobId={} attempt={} exception={}", job.jobId(), job.attempt(), e.getCause() == null ? "?" : e.getCause().getClass().getSimpleName());
            result = null;
            unexpected = true;
        }
        try {
            settle(job, unexpected ? null : result, contextIds);
        } catch (RuntimeException e) { // 불변식 위반 등: 롤백됐고 RUNNING 이 남아 lease 복구가 처리한다
            log.error("완료 처리 실패(RUNNING 유지): jobId={} attempt={} exception={}", job.jobId(), job.attempt(), e.getClass().getSimpleName());
        }
        return new Handoff(true, false);
    }

    private record Loaded(TargetRow target, List<ContextRow> recent) {}

    /**
     * 모델을 호출하지 않고 작업을 닫는다(fencing UPDATE 만, 예산 UPDATE 없음 — 소비된 슬롯 유지). 호출 스레드를 만들지 않았으므로 허가증은 {@code runOnce} 의 finally 가 반납한다.
     * 완료 UPDATE 가 실패하면 RUNNING 이 남고 lease 복구가 처리한다. 로그에는 jobId·attempt·고정 사유만 남긴다.
     */
    private Handoff closeWithoutCall(ClaimResult.Claimed job, String status, String failureCode, String reason) {
        try {
            CompletionOutcome outcome = completer.finish(job, status, failureCode, completer.newDeadline());
            if (outcome == CompletionOutcome.APPLIED_TERMINAL) {
                log.warn("호출 전 종료: jobId={} attempt={} status={} reason={}", job.jobId(), job.attempt(), status, reason);
            } else { // ABANDONED(완료 UPDATE 포기, RUNNING 유지)·FENCED_NOOP(복구 등이 먼저 닫음): 종료한 것처럼 기록하지 않는다
                log.warn("호출 전 종료 미적용: jobId={} attempt={} reason={} outcome={}", job.jobId(), job.attempt(), reason, outcome);
            }
        } catch (RuntimeException e) {
            log.error("호출 전 종료 처리 실패(RUNNING 유지): jobId={} attempt={} reason={} exception={}", job.jobId(), job.attempt(), reason, e.getClass().getSimpleName());
        }
        return new Handoff(false, false);
    }

    /** null 결과 = 예기치 않은 호출 예외(UNEXPECTED, 재시도하지 않음). */
    private CompletionOutcome settle(ClaimResult.Claimed job, AiReplyResult result, List<UUID> contextIds) {
        long deadline = completer.newDeadline();
        if (result == null) {
            return completer.finish(job, "FAILED", "UNEXPECTED", deadline);
        }
        return switch (result) {
            case AiReplyResult.Reply reply -> {
                String body = AiOutputValidator.validate(reply.text());
                if (body == null || reply.modelId() == null || reply.promptVersion() == null) {
                    log.warn("모델 출력 검증 실패: jobId={} attempt={} failureCode=INVALID_OUTPUT", job.jobId(), job.attempt());
                    yield completer.finish(job, "FAILED", "INVALID_OUTPUT", deadline);
                }
                yield completer.completeReply(job, body, reply, contextIds, deadline);
            }
            case AiReplyResult.Skip skip -> completer.finish(job, "SKIPPED", null, deadline);
            case AiReplyResult.Transient t -> completer.transientFailure(job, deadline);
            case AiReplyResult.Permanent p -> completer.finish(job, "FAILED", "PERMANENT_ERROR", deadline);
        };
    }

    private static void cancel(Future<?> future, CallTask task) {
        future.cancel(true); // 인터럽트일 뿐 실제 중단은 호출 코드에 달렸다
        task.abandonIfNotStarted();
    }

    /** 허가증 한 장. 이중 반납을 막는다. */
    static final class Permit {
        private final Semaphore sem;
        private final AtomicBoolean released = new AtomicBoolean();

        Permit(Semaphore sem) {
            this.sem = sem;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                sem.release();
            }
        }
    }

    /**
     * 호출 스레드에서 도는 작업. DB 에 접근하지 않는다. 시작하면 끝날 때(finally) 허가증을 반납한다.
     * 시작 전에 취소된 FutureTask 는 call() 이 호출되지 않으므로 스케줄러가 {@link #abandonIfNotStarted} 로 대신 반납한다(상태 CAS 로 한쪽만 반납).
     */
    static final class CallTask implements Callable<AiReplyResult> {
        private static final int NEW = 0;
        private static final int STARTED = 1;
        private static final int ABANDONED = 2;

        private final AiReplyClient client;
        private final AiReplyRequest request;
        private final Permit permit;
        private final AtomicInteger state = new AtomicInteger(NEW);

        CallTask(AiReplyClient client, AiReplyRequest request, Permit permit) {
            this.client = client;
            this.request = request;
            this.permit = permit;
        }

        @Override
        public AiReplyResult call() throws InterruptedException {
            if (!state.compareAndSet(NEW, STARTED)) {
                return null; // 이미 포기됨(스케줄러가 허가증을 반납했다)
            }
            try {
                return client.generate(request);
            } finally {
                permit.release();
            }
        }

        void abandonIfNotStarted() {
            if (state.compareAndSet(NEW, ABANDONED)) {
                permit.release();
            }
        }
    }
}
