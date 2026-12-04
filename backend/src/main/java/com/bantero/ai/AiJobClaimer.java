package com.bantero.ai;

import com.bantero.ai.AiWorkerRepository.JobRow;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * claim 트랜잭션(계약 §3.1.4 #4~#14, 정산 R). 모델 호출은 이 트랜잭션 밖이다. 프록시 자기호출을 피하려고 러너와 별도 빈이며 {@link TransactionTemplate} 을 쓴다.
 *
 * <p>순서: 작업 행 {@code FOR NO KEY UPDATE SKIP LOCKED}(만료된 RUNNING 먼저, 없으면 QUEUED) → 트리거 상태 읽기(락 없음) → 예산(날짜 오름차순) → 작업 UPDATE.
 * 시각과 UTC 예산 날짜는 {@link Clock} 에서 한 번 계산한 같은 순간이다(R3.1). 예산 (b)(c) 가 0행이면 불변식 위반이라 롤백하고 예외를 던진다
 * (임의로 해제·보정하지 않는다). 예외는 {@link ClaimFailure}(단계·jobId 포함)로 감싸 던지고 분류·서킷은 {@link ClaimFailureGuard} 가 맡는다(F4 1단계).
 */
@Component
public class AiJobClaimer {

    private static final Logger log = LoggerFactory.getLogger(AiJobClaimer.class);

    private final AiWorkerRepository repo;
    private final AiSettings ai;
    private final AiWorkerSettings worker;
    private final Clock clock;
    private final TransactionTemplate tx;

    public AiJobClaimer(AiWorkerRepository repo, AiSettings ai, AiWorkerSettings worker, Clock clock, PlatformTransactionManager tm) {
        this.repo = repo;
        this.ai = ai;
        this.worker = worker;
        this.clock = clock;
        this.tx = new TransactionTemplate(tm);
    }

    /**
     * claim 한 번. 예외는 {@link ClaimFailure}(단계·PICK 행 jobId·원 예외)로 감싸 던진다. 이미 롤백됐고 락은 풀린 뒤이며, 이 안에서 로그·DB 작업을 하지 않는다.
     * 콜백이 정상 종료한 뒤의 예외는 COMMIT 단계다(결과 불명).
     */
    public ClaimResult claim() {
        ClaimContext ctx = new ClaimContext();
        try {
            return tx.execute(status -> {
                ClaimResult result = doClaim(ctx);
                ctx.phase = ClaimPhase.COMMIT;
                return result;
            });
        } catch (RuntimeException e) {
            throw new ClaimFailure(ctx.phase, ctx.pickedJobId, ctx.seen, e);
        }
    }

    private ClaimResult doClaim(ClaimContext ctx) {
        ctx.phase = ClaimPhase.PICK;
        repo.setLockTimeoutMs(5000);
        Instant instant = clock.instant();
        OffsetDateTime now = OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
        LocalDate today = LocalDate.ofInstant(instant, ZoneOffset.UTC);
        JobRow job;
        try {
            Optional<JobRow> expired = repo.pickExpiredRunning(now);
            job = expired.isPresent() ? expired.get() : repo.pickQueued(now).orElse(null);
        } catch (AiWorkerRepository.RowMappingException e) {
            ctx.phase = ClaimPhase.MAP;
            ctx.pickedJobId = e.jobId();
            ctx.seen = e.seen();
            throw e;
        }
        if (job == null) {
            return new ClaimResult.Empty();
        }
        ctx.pickedJobId = job.id(); // jobId 는 PICK 결과 행에서만 얻는다
        ctx.seen = job.seen();
        return "RUNNING".equals(job.status()) ? recover(ctx, job, now, today) : claimQueued(ctx, job, now, today);
    }

    /** 정산표 #11~#14: 만료된 RUNNING. 취소(#14)가 한도 도달(#13)보다 우선(P1). 이미 소비됐으므로 해제할 예약이 없다. */
    private ClaimResult recover(ClaimContext ctx, JobRow job, OffsetDateTime now, LocalDate today) {
        if (!isActive(ctx, job)) {
            expectOne(ctx, ClaimPhase.JOB_UPDATE, () -> repo.closeClaimed(job.id(), "RUNNING", job.attemptCount(), "CANCELLED", null, now));
            log.info("lease 만료 복구 중 트리거 삭제로 취소: jobId={} attempt={}", job.id(), job.attemptCount());
            return new ClaimResult.Cancelled(job.id());
        }
        if (job.attemptCount() >= worker.maxAttempts()) {
            expectOne(ctx, ClaimPhase.JOB_UPDATE, () -> repo.closeClaimed(job.id(), "RUNNING", job.attemptCount(), "FAILED", "LEASE_EXPIRED", now));
            log.warn("시도 한도에 도달한 lease 만료 작업을 종료: jobId={} attempt={} failureCode=LEASE_EXPIRED", job.id(), job.attemptCount());
            return new ClaimResult.Cleaned(job.id());
        }
        if (consumeNew(ctx, today) == 0) {
            expectOne(ctx, ClaimPhase.JOB_UPDATE, () -> repo.closeClaimed(job.id(), "RUNNING", job.attemptCount(), "FAILED", "BUDGET_LIMIT", now));
            log.warn("복구 중 일일 한도 도달: jobId={} failureCode=BUDGET_LIMIT", job.id());
            return new ClaimResult.BudgetLimited(job.id());
        }
        return start(ctx, job, now);
    }

    /** 정산표 #4~#10: QUEUED. */
    private ClaimResult claimQueued(ClaimContext ctx, JobRow job, OffsetDateTime now, LocalDate today) {
        if (job.attemptCount() >= worker.maxAttempts()) { // B1 정리(예산을 건드리지 않는다, 트리거도 읽지 않는다)
            expectOne(ctx, ClaimPhase.JOB_UPDATE, () -> repo.cleanExhausted(job.id(), worker.maxAttempts(), now));
            log.warn("시도 한도에 도달한 QUEUED 작업을 정리: jobId={} attempt={} failureCode=ATTEMPTS_EXHAUSTED", job.id(), job.attemptCount());
            return new ClaimResult.Cleaned(job.id());
        }
        LocalDate reserved = job.reservedBudgetDate(); // attempt 0 일 때만 non-null (ck_ai_reply_jobs_reservation)
        if (!isActive(ctx, job)) { // #7, #10
            expectOne(ctx, ClaimPhase.JOB_UPDATE, () -> repo.closeClaimed(job.id(), "QUEUED", job.attemptCount(), "CANCELLED", null, now));
            if (reserved != null) {
                expectOne(ctx, ClaimPhase.BUDGET_C, () -> repo.budgetRelease(reserved));
            }
            log.info("호출 전 취소(트리거 삭제): jobId={}", job.id());
            return new ClaimResult.Cancelled(job.id());
        }
        boolean consumed;
        if (reserved == null) { // #8 재시도: 예약 없이 소비 한 칸
            consumed = consumeNew(ctx, today) == 1;
        } else if (reserved.equals(today)) { // #4
            expectOne(ctx, ClaimPhase.BUDGET_B, () -> repo.budgetConsumeReserved(reserved));
            consumed = true;
        } else if (reserved.isBefore(today)) { // #5·#6: 날짜 오름차순 D 해제 → E 획득
            expectOne(ctx, ClaimPhase.BUDGET_C, () -> repo.budgetRelease(reserved));
            consumed = consumeNew(ctx, today) == 1;
        } else { // E < D (시계 오차 가정): 같은 오름차순 규칙으로 E 먼저
            consumed = consumeNew(ctx, today) == 1;
            expectOne(ctx, ClaimPhase.BUDGET_C, () -> repo.budgetRelease(reserved));
        }
        if (!consumed) { // #6·#9
            expectOne(ctx, ClaimPhase.JOB_UPDATE, () -> repo.closeClaimed(job.id(), "QUEUED", job.attemptCount(), "FAILED", "BUDGET_LIMIT", now));
            log.warn("일일 한도 도달로 종료: jobId={} failureCode=BUDGET_LIMIT", job.id());
            return new ClaimResult.BudgetLimited(job.id());
        }
        return start(ctx, job, now);
    }

    private ClaimResult start(ClaimContext ctx, JobRow job, OffsetDateTime now) {
        ctx.phase = ClaimPhase.JOB_UPDATE;
        OffsetDateTime lease = now.plusSeconds(worker.leaseSeconds());
        expectOne(ctx, ClaimPhase.JOB_UPDATE, () -> repo.startRunning(job.id(), job.status(), job.attemptCount(), lease, now));
        return new ClaimResult.Claimed(job.id(), job.attemptCount() + 1, job.triggerCommentId(), job.agentId(), lease);
    }

    /** 락 없이 읽는 트리거 상태. 행이 없으면 FK 로 불가능한 불변식 위반이다. */
    private boolean isActive(ClaimContext ctx, JobRow job) {
        ctx.phase = ClaimPhase.TRIGGER_READ;
        String status = repo.triggerStatus(job.triggerCommentId())
                .orElseThrow(() -> new ClaimInvariantException("작업의 트리거 댓글이 없어요(FK 로 불가능한 상태)"));
        return "ACTIVE".equals(status);
    }

    /** 행 락을 쥔 상태의 UPDATE 와 예산 (b)(c) 는 반드시 1행이다. 아니면 롤백한다. */
    private int consumeNew(ClaimContext ctx, LocalDate today) {
        ctx.phase = ClaimPhase.BUDGET_D;
        return repo.budgetConsumeNew(today, ai.dailyLimit());
    }

    /** 문장 실행 직전에 단계를 표시한다(예외가 어느 단계에서 났는지 분류가 알아야 한다). */
    private static void expectOne(ClaimContext ctx, ClaimPhase phase, java.util.function.IntSupplier statement) {
        ctx.phase = phase;
        expectOne(statement.getAsInt());
    }

    private static void expectOne(int rows) {
        if (rows != 1) {
            throw new ClaimInvariantException("claim 의 UPDATE 가 1행이 아니에요: " + rows);
        }
    }
}
