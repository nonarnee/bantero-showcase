package com.bantero.ai;

import com.bantero.ai.AiWorkerRepository.JobSnapshot;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 완료 트랜잭션(계약 §3.1.5, §4.1). RUNNING 에서 나가는 모든 UPDATE 는 {@code status='RUNNING' and attempt_count=:n} 으로 fencing 한다.
 *
 * <p>Reply: 트리거 {@code FOR SHARE}(status 필터 없음) → 작업 fencing UPDATE → <b>정확히 1행일 때만</b> AI 댓글 INSERT. INSERT 가 1행이 아니면 예외로 전체를 롤백한다
 * (작업·댓글이 함께 커밋되거나 함께 사라진다; 예산은 완료가 만지지 않는다). 작업 UPDATE 가 0행이면 쓰지 않고 트랜잭션을 끝낸 뒤
 * 별도 READ COMMITTED 읽기 전용 트랜잭션에서 진단한다({@link #diagnose}).
 *
 * <p>SQL 예외만 마감 시각(설계상 시간 예산) 안에서 재시도한다. 0행은 재시도 트리거가 아니다. 모두 실패하면 {@link CompletionOutcome#ABANDONED} 로 RUNNING 을 남기고 lease 복구에 맡긴다.
 */
@Component
public class AiJobCompleter {

    private static final Logger log = LoggerFactory.getLogger(AiJobCompleter.class);
    private static final int MAX_TRIES = 3; // 최초 + 재시도 최대 2회
    private static final long LOCK_TIMEOUT_CAP_MS = 5000;

    private final AiWorkerRepository repo;
    private final AiWorkerSettings worker;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnlyRc;

    public AiJobCompleter(AiWorkerRepository repo, AiWorkerSettings worker, Clock clock, PlatformTransactionManager tm) {
        this.repo = repo;
        this.worker = worker;
        this.clock = clock;
        this.tx = new TransactionTemplate(tm);
        this.readOnlyRc = new TransactionTemplate(tm);
        this.readOnlyRc.setReadOnly(true);
        this.readOnlyRc.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 마감 시각(nanoTime). 호출자가 완료 시작 시점에 한 번 만든다. */
    public long newDeadline() {
        return System.nanoTime() + Duration.ofMillis(worker.completionBudgetMs()).toNanos();
    }

    private enum Step { APPLIED, APPLIED_CANCELLED, ZERO }

    public CompletionOutcome completeReply(ClaimResult.Claimed job, String body, AiReplyResult.Reply reply, List<UUID> contextIds, long deadlineNanos) {
        Step step;
        try {
            step = withRetry(deadlineNanos, "reply", () -> tx.execute(s -> {
                repo.setLockTimeoutMs(lockTimeoutMs(deadlineNanos));
                OffsetDateTime now = now();
                String trigger = repo.lockTriggerShare(job.triggerCommentId())
                        .orElseThrow(() -> new IllegalStateException("작업의 트리거 댓글이 없어요: jobId=" + job.jobId()));
                if ("ACTIVE".equals(trigger)) {
                    int updated = repo.completeSucceeded(job.jobId(), job.attempt(), reply.modelId(), reply.promptVersion(), contextIds, now);
                    if (updated == 0) {
                        return Step.ZERO;
                    }
                    requireOne(updated, "작업 SUCCEEDED UPDATE");
                    requireOne(repo.insertAiComment(UUID.randomUUID(), job.jobId(), job.triggerCommentId(), job.agentId(), body), "AI 댓글 INSERT");
                    return Step.APPLIED;
                }
                int updated = repo.finishRunning(job.jobId(), job.attempt(), "CANCELLED", null, now);
                if (updated == 0) {
                    return Step.ZERO;
                }
                requireOne(updated, "작업 CANCELLED UPDATE");
                return Step.APPLIED_CANCELLED;
            }));
        } catch (RetriesExhausted e) {
            return CompletionOutcome.ABANDONED;
        }
        return switch (step) {
            case APPLIED -> {
                log.info("AI 답글 완료: jobId={} attempt={} status=SUCCEEDED", job.jobId(), job.attempt());
                yield CompletionOutcome.APPLIED;
            }
            case APPLIED_CANCELLED -> {
                log.info("완료 중 트리거 삭제 확인, 결과 폐기: jobId={} attempt={} status=CANCELLED", job.jobId(), job.attempt());
                yield CompletionOutcome.APPLIED_CANCELLED;
            }
            case ZERO -> diagnose(job);
        };
    }

    /** SKIPPED(failureCode null) 또는 FAILED(failureCode). */
    public CompletionOutcome finish(ClaimResult.Claimed job, String status, String failureCode, long deadlineNanos) {
        Integer rows;
        try {
            rows = withRetry(deadlineNanos, "finish", () -> tx.execute(s -> {
                repo.setLockTimeoutMs(lockTimeoutMs(deadlineNanos));
                return repo.finishRunning(job.jobId(), job.attempt(), status, failureCode, now());
            }));
        } catch (RetriesExhausted e) {
            return CompletionOutcome.ABANDONED;
        }
        return report(job, status, failureCode, rows);
    }

    /** Transient: 시도 한도 미만이면 backoff 뒤 QUEUED, 도달하면 FAILED(TRANSIENT_ERROR). */
    public CompletionOutcome transientFailure(ClaimResult.Claimed job, long deadlineNanos) {
        java.util.Optional<String> next;
        try {
            next = withRetry(deadlineNanos, "transient", () -> tx.execute(s -> {
                repo.setLockTimeoutMs(lockTimeoutMs(deadlineNanos));
                OffsetDateTime now = now();
                return repo.transientFailure(job.jobId(), job.attempt(), worker.maxAttempts(), now.plusSeconds(worker.transientBackoffSeconds()), now);
            }));
        } catch (RetriesExhausted e) {
            return CompletionOutcome.ABANDONED;
        }
        return report(job, next.orElse(null), "QUEUED".equals(next.orElse(null)) ? null : "TRANSIENT_ERROR", next.isPresent() ? 1 : 0);
    }

    private CompletionOutcome report(ClaimResult.Claimed job, String status, String code, int rows) {
        if (rows == 0) {
            log.warn("완료 UPDATE 0행(fencing): jobId={} attempt={}", job.jobId(), job.attempt());
            return CompletionOutcome.FENCED_NOOP;
        }
        log.info("작업 전이: jobId={} attempt={} status={} failureCode={}", job.jobId(), job.attempt(), status, code);
        return CompletionOutcome.APPLIED_TERMINAL;
    }

    /**
     * 0행 진단(N3). 완료 트랜잭션이 끝난 뒤의 별도 READ COMMITTED 읽기 전용 트랜잭션, 락 없음, 한 문장.
     * 한 번 0행이면 {@code (RUNNING, n)} 은 다시 성립하지 않으므로(attempt 는 claim 에서만 오르고 종료 상태는 흡수 상태) 이 판정은 로그·보고용이다.
     */
    CompletionOutcome diagnose(ClaimResult.Claimed job) {
        JobSnapshot snap = readOnlyRc.execute(s -> repo.snapshot(job.jobId()).orElse(null));
        if (snap == null) {
            log.error("완료 0행인데 작업 행이 없어요: jobId={} attempt={}", job.jobId(), job.attempt());
            return CompletionOutcome.ANOMALY;
        }
        int n = job.attempt();
        switch (snap.status()) {
            case "SUCCEEDED" -> {
                if (!snap.hasResultComment()) {
                    log.error("SUCCEEDED 인데 결과 댓글이 없어요(불변식 위반): jobId={} attempt={}", job.jobId(), n);
                    return CompletionOutcome.ANOMALY;
                }
                if (snap.attemptCount() == n) {
                    log.info("이미 반영된 완료(멱등 성공): jobId={} attempt={}", job.jobId(), n);
                    return CompletionOutcome.ALREADY_APPLIED;
                }
                log.info("더 새 시도가 이미 성공: jobId={} attempt={} currentAttempt={}", job.jobId(), n, snap.attemptCount());
                return CompletionOutcome.SUPERSEDED;
            }
            case "CANCELLED" -> {
                log.info("이미 취소로 닫힘: jobId={} attempt={}", job.jobId(), n);
                return CompletionOutcome.CLOSED_CANCELLED;
            }
            case "FAILED" -> {
                if ("LEASE_EXPIRED".equals(snap.failureCode()) && snap.attemptCount() == n) {
                    log.warn("복구가 먼저 닫음, 모델 결과 소실: jobId={} attempt={} failureCode=LEASE_EXPIRED", job.jobId(), n);
                    return CompletionOutcome.LOST_TO_RECOVERY;
                }
                log.warn("이미 FAILED 로 닫힘: jobId={} attempt={} currentAttempt={} failureCode={}", job.jobId(), n, snap.attemptCount(), snap.failureCode());
                return CompletionOutcome.CLOSED_OTHER;
            }
            case "SKIPPED" -> {
                log.warn("이미 SKIPPED 로 닫힘: jobId={} attempt={}", job.jobId(), n);
                return CompletionOutcome.CLOSED_OTHER;
            }
            default -> { // RUNNING 또는 QUEUED
                if (snap.attemptCount() > n) {
                    log.warn("재점유됨: jobId={} attempt={} currentAttempt={}", job.jobId(), n, snap.attemptCount());
                    return CompletionOutcome.SUPERSEDED;
                }
                log.error("완료 0행인데 같은 attempt 가 {} 상태예요(불변식 위반): jobId={} attempt={}", snap.status(), job.jobId(), n);
                return CompletionOutcome.ANOMALY;
            }
        }
    }

    private static class RetriesExhausted extends RuntimeException {
        RetriesExhausted() {
            super(null, null, false, false);
        }
    }

    /** SQL 예외만 재시도한다(최초 포함 3회, 마감 시각 안에서). 로그에는 예외 클래스만 남긴다(메시지에 행 값이 들어갈 수 있다). */
    private <T> T withRetry(long deadlineNanos, String what, Supplier<T> action) {
        for (int i = 1; i <= MAX_TRIES; i++) {
            if (System.nanoTime() - deadlineNanos >= 0) {
                log.error("완료 시간 예산을 넘겨 포기(RUNNING 유지, lease 복구에 맡김): phase={}", what);
                throw new RetriesExhausted();
            }
            try {
                return action.get();
            } catch (org.springframework.dao.DataIntegrityViolationException e) {
                // 제약 위반(23505 등)은 결함 신호다. 같은 결과로 재시도하지 않고 lease 복구에 맡긴다.
                log.error("완료 중 제약 위반(결함 신호), 재시도하지 않음: phase={} exception={}", what, e.getClass().getSimpleName());
                throw new RetriesExhausted();
            } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException e) {
                log.warn("완료 트랜잭션 실패: phase={} try={} exception={}", what, i, e.getClass().getSimpleName());
            }
        }
        log.error("완료 재시도를 모두 실패해 포기(RUNNING 유지, lease 복구에 맡김): phase={}", what);
        throw new RetriesExhausted();
    }

    private long lockTimeoutMs(long deadlineNanos) {
        long remaining = Duration.ofNanos(deadlineNanos - System.nanoTime()).toMillis();
        return Math.max(1, Math.min(LOCK_TIMEOUT_CAP_MS, remaining));
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static void requireOne(int rows, String what) {
        if (rows != 1) {
            throw new IllegalStateException(what + " 가 1행이 아니에요: " + rows);
        }
    }
}
