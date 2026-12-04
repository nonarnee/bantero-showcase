package com.bantero.ai;

import com.bantero.ai.AiWorkerRepository.LockedJob;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * F4 2단계 실패 기록(설계 §5, 2단계 범위로 축소: 종결·예약 해제 없음). claim 트랜잭션이 이미 롤백돼 락이 풀린 뒤 <b>새 트랜잭션</b>에서
 * R1(행 락 + 현재 세대 읽기) → Java 비교 → R2(count+1, 재선택 시각 연장)를 같은 트랜잭션·같은 행 락 아래에서 실행한다.
 *
 * <p>"잠금 후 검증": 0행의 원인을 구분하려고 조건부 UPDATE 하나 대신 R1 로 먼저 현재 값을 읽어 정상 경합을 판정한다. 락을 쥔 채 R2 가 0행이면 불변식 위반이다.
 * 이 트랜잭션은 {@code ai_reply_jobs} 한 행만 잡고 예산·comments 를 건드리지 않는다. 모든 SQL 은 구현 시험(Testcontainers) 전까지 {@code [미검증]} 이다.
 * 3회 이후 5분 backoff 반복(RECORD 경로)은 3단계({@code FAILED(CLAIM_FAILED)}·예약 해제) 이전의 <b>임시 정책</b>이며 poison 문제를 완전히 해결하지 않는다.
 *
 * <p>같은 R0·R1·판정 구조에서 R2 자리에 <b>보류 UPDATE</b>(HOLD 경로, F4 3a)도 실행한다: BUDGET_INCONSISTENT 로 claim 이 롤백된 작업의 가시 시각만 미루고 count·상태·예약·예산은 바꾸지 않는다.
 * 보류 트랜잭션이 실패하면 같은 작업이 다시 선택되는 반복은 해소되지 않는다(진단·서킷 입력만 한다).
 *
 * <p><b>F4 3b 종결</b>: 종결 설정이 켜져 있고({@code claim-failure-terminal.enabled}, 기본 false) 3회째 실패이며 인스턴스당 속도 상한(5건/10분)에 걸리지 않으면
 * R2 자리에서 {@code FAILED(CLAIM_FAILED)} 로 닫고, 작업이 쥔 예약이 있으면(QUEUED attempt 0) 같은 트랜잭션에서 <b>작업이 쥔 날짜</b>의 예산을 해제한다.
 * 해제가 0행이면 트랜잭션 전체를 롤백한다(작업·예산 불변). 예산 행 락 대기 초과(55P03)는 {@code TERMINATION_BUDGET_LOCK_BUSY}(정상 경합)이며 새 트랜잭션(DELAY)에서
 * 가시 시각만 30초 미룬다. 락 순서는 claim 과 같다: 작업 행 → 예산 행.
 */
public class ClaimFailureRecorder {

    public enum Outcome {
        /** count+1 과 재선택 시각 연장 완료. */
        RECORDED,
        /** 정상 경합: R1 에서 status·attempt 가 seen 과 다름(다른 워커 claim·완료·취소 등으로 세대가 바뀜). */
        SUPERSEDED,
        /** 정상 경합: 같은 세대에서 이미 count 가 올라가 있음(중복 기록 방지, 안전한 과소 집계). */
        ALREADY_RECORDED,
        /** 정상 경합: lock_timeout 안에 행 락을 얻지 못함(55P03). 재시도하지 않는다. */
        LOCK_BUSY,
        /** 정상 경합 방어: 기록 대상 상태(QUEUED·RUNNING)가 아님. */
        NOT_RECORDABLE,
        /** 이상: 어떤 코드도 작업 행을 삭제하지 않는다. */
        ROW_MISSING,
        /** 이상: 같은 세대에서 count 가 seen 보다 작을 수 없다(리셋은 attempt+1 과 함께만). */
        COUNT_REGRESSED,
        /** 이상: 같은 status·attempt·count 인데 예약 날짜가 다름(ck_ai_reply_jobs_reservation 상 불가). */
        RESERVATION_MISMATCH,
        /** 이상: 행 락을 쥔 상태에서 R2 가 0행. */
        UPDATE_ZERO_UNDER_LOCK,
        /** 기록 트랜잭션 자체 실패(서킷 입력). */
        RECORD_FAILED,
        /** B 보류 완료: 가시 시각만 +1시간(작업 상태·시도·실패 횟수·예약·예산 불변). */
        HELD,
        /** 보류 트랜잭션 자체 실패(서킷 입력). 보류가 안 되면 같은 작업이 매 폴링 다시 선택되므로 진단하고 서킷에 알린다. */
        HOLD_FAILED,
        /** F4 3b: 종결 완료(FAILED(CLAIM_FAILED), 예약이 있었으면 같은 트랜잭션에서 해제). 인스턴스 속도 상한에 센다. */
        TERMINATED,
        /** F4 3b: 종결 대상이었으나 인스턴스 속도 상한(5건/10분)에 걸려 종결하지 않고 비종결 기록(count+1, backoff)만 했다. */
        TERMINATION_CAPPED,
        /** F4 3b: 종결의 예산 해제가 예산 행 락 대기 초과(55P03)로 실패했다. 정상 경합: count 불변, 서킷 비입력. 호출자가 DELAY 로 재선택을 늦춘다. */
        TERMINATION_BUDGET_LOCK_BUSY,
        /** F4 3b: 종결의 예산 해제 {@code (c)} 가 0행이라 전체 롤백했다(작업 QUEUED·count·예산 불변). 호출자가 3a B 보류를 실행한다. 서킷 비입력, ERROR. */
        TERMINATION_BUDGET_MISMATCH,
        /** F4 3b: 예산 락 경합 뒤 가시 시각을 30초 미뤘다(상태·시도·count·예약·예산 불변). */
        BUDGET_LOCK_DELAYED,
        /** F4 3b: 지연 트랜잭션 자체 실패(DB 오류 등). ERROR, 서킷 입력. */
        DELAY_FAILED
    }

    /** 종결 속도 상한: 인스턴스당 10분 창에 5건(CEO 2026-11-14). 설정으로 열지 않는다. */
    static final int TERMINATION_CAP = 5;
    static final Duration TERMINATION_WINDOW = Duration.ofMinutes(10);

    private enum Mode { RECORD, HOLD, DELAY }

    /** 결과. {@code failedClass}·{@code failedSqlState} 는 RECORD_FAILED 일 때만 값이 있다(로그 경계: 클래스 이름과 SQLState 만). */
    public record Result(Outcome outcome, int newCount, long backoffSeconds, String failedClass, String failedSqlState) {
        static Result of(Outcome outcome) {
            return new Result(outcome, 0, 0, null, null);
        }
    }

    private final AiWorkerRepository repo;
    private final PlatformTransactionManager tm;
    private final Clock clock;
    private final ClaimFailureRecordSettings settings;
    private final ClaimFailureGuard guard;
    /** 인스턴스 메모리 슬라이딩 창: <b>커밋에 성공한</b> 종결 시각만 센다(롤백·0행은 슬롯을 쓰지 않는다). 재시작하면 비워지고 인스턴스끼리 공유하지 않는다. */
    private final ArrayDeque<Instant> terminations = new ArrayDeque<>();

    public ClaimFailureRecorder(AiWorkerRepository repo, PlatformTransactionManager tm, Clock clock, ClaimFailureRecordSettings settings,
                                ClaimFailureGuard guard) {
        this.repo = repo;
        this.tm = tm;
        this.clock = clock;
        this.settings = settings;
        this.guard = guard;
    }

    /**
     * claim 예외 하나를 처리한다: 가드가 분류·로그·서킷 입력을 하고, 귀속 가능하며 시스템 결함이 의심되지 않을 때만 작업 행에 기록한다.
     * 설정이 꺼져 있으면 가드까지만 호출한다(1단계 동작).
     */
    public void handle(ClaimFailure failure) {
        ClaimFailureGuard.Decision decision = guard.onClaimFailure(failure);
        if (!settings.enabled()) {
            return;
        }
        if (decision.classification().kind() == ClaimClassification.Kind.BUDGET_INCONSISTENT) {
            holdBudgetInconsistent(failure);
            return;
        }
        if (decision.skip() == ClaimFailureGuard.SkipReason.NOT_ATTRIBUTABLE) {
            return;
        }
        UUID jobId = failure.pickedJobId();
        if (decision.skip() == ClaimFailureGuard.SkipReason.SYSTEM_SUSPECTED) {
            guard.logger().recordSkipped(ClaimFailureLogger.SkipReason.SYSTEM_SUSPECTED, jobId, failure.phase());
            return;
        }
        ClaimSeen seen = failure.seen();
        if (seen == null || !("QUEUED".equals(seen.status()) || "RUNNING".equals(seen.status()))) {
            // 세대를 안전하게 확인할 수 없다(MAP 실패에서 세대 네 컬럼을 읽지 못함): 실패 횟수를 올리지 않고 진단·서킷 경로(이미 완료)에만 맡긴다
            guard.logger().recordSkipped(ClaimFailureLogger.SkipReason.NO_SEEN, jobId, failure.phase());
            return;
        }
        Result result = record(jobId, seen);
        guard.onRecordResult(jobId, failure.phase(), seen, result);
        if (result.outcome() == Outcome.TERMINATED) {
            int inWindow = terminationsInWindow();
            if (inWindow * 2 >= TERMINATION_CAP) {
                guard.logger().terminationRateHigh(inWindow, TERMINATION_CAP);
            }
        } else if (result.outcome() == Outcome.TERMINATION_BUDGET_LOCK_BUSY) {
            // 정상 예산 락 경합: 별도 트랜잭션에서 가시 시각만 30초 미룬다(그러지 않으면 같은 작업이 다음 폴링에 다시 선택돼 락 대기를 반복한다)
            guard.onDelayResult(jobId, failure.phase(), seen, delay(jobId, seen));
        } else if (result.outcome() == Outcome.TERMINATION_BUDGET_MISMATCH) {
            // 종결 트랜잭션은 롤백됐다. 같은 작업의 즉시 재선택 루프를 막으려고 3a B 보류를 별도 트랜잭션으로 실행한다
            guard.onHoldResult(jobId, failure.phase(), seen, hold(jobId, seen));
        }
    }

    /**
     * B 보류(설계 §13 #4, F4 3a): 예산 정합성 문제(BUDGET_INCONSISTENT)로 claim 이 롤백된 작업의 가시 시각만 1시간 미룬다. ERROR 는 분류 로그가 이미 남겼다.
     * 작업 상태·시도·실패 횟수·예약 날짜·예산은 바꾸지 않고 임의 보정·해제도 하지 않는다. 시스템 결함 의심 가드는 적용하지 않는다: 보류는 시각만 미루는 보수적 쓰기이고
     * BUDGET_INCONSISTENT 는 연결·자원 오류보다 뒤에 분류돼 시스템 결함이 아니다. 세대를 확인할 수 없으면(seen 없음) 건너뛴다.
     * 이 보류도 실패할 수 있으며(DB 오류 등) 그러면 같은 작업이 매 폴링 다시 선택된다 — 그 실패는 진단하고 서킷 입력으로 넘기지만 무한 반복이 완전히 해소되는 것은 아니다.
     */
    private void holdBudgetInconsistent(ClaimFailure failure) {
        UUID jobId = failure.pickedJobId();
        ClaimSeen seen = failure.seen();
        if (jobId == null || seen == null || !("QUEUED".equals(seen.status()) || "RUNNING".equals(seen.status()))) {
            guard.logger().recordSkipped(ClaimFailureLogger.SkipReason.NO_SEEN, jobId, failure.phase());
            return;
        }
        guard.onHoldResult(jobId, failure.phase(), seen, hold(jobId, seen));
    }

    /** 시험이 직접 부른다. 연결 계열 오류에 한해 재시도하고(최대 {@code maxRetries}회, 합계 {@code retryDeadlineMs}), 55P03 은 재시도하지 않는다. */
    Result record(UUID jobId, ClaimSeen seen) {
        return run(jobId, seen, Mode.RECORD);
    }

    /** 시험이 직접 부른다. {@link #record} 와 같은 R0·R1·판정 구조에서 R2 대신 보류 UPDATE 를 실행한다. */
    Result hold(UUID jobId, ClaimSeen seen) {
        return run(jobId, seen, Mode.HOLD);
    }

    /** 시험이 직접 부른다. 같은 구조에서 예산 락 경합 지연 UPDATE(30초, {@code greatest})를 실행한다. 보류(HOLD)와 모드·결과를 분리했다. */
    Result delay(UUID jobId, ClaimSeen seen) {
        return run(jobId, seen, Mode.DELAY);
    }

    /** 시험·알람용: 지금 창 안에서 커밋된 종결 수. */
    synchronized int terminationsInWindow() {
        pruneTerminations(clock.instant());
        return terminations.size();
    }

    /** 시험용: 속도 상한 기록을 비운다(공유 컨텍스트에서 시험 사이 초기화). */
    synchronized void resetTerminations() {
        terminations.clear();
    }

    private synchronized boolean terminationCapReached(Instant now) {
        pruneTerminations(now);
        return terminations.size() >= TERMINATION_CAP;
    }

    private synchronized void noteCommittedTermination(Instant now) {
        pruneTerminations(now);
        terminations.addLast(now);
    }

    private void pruneTerminations(Instant now) {
        Instant cutoff = now.minus(TERMINATION_WINDOW);
        while (!terminations.isEmpty() && !terminations.peekFirst().isAfter(cutoff)) {
            terminations.removeFirst();
        }
    }

    private Result run(UUID jobId, ClaimSeen seen, Mode mode) {
        long deadline = System.nanoTime() + settings.retryDeadlineMs() * 1_000_000L;
        RuntimeException last = null;
        for (int attempt = 0; attempt <= settings.maxRetries(); attempt++) {
            AtomicBoolean budgetPhase = new AtomicBoolean(); // 시도마다 새로 만든다: 이전 시도의 표시가 다음 시도의 작업 행 락 경합을 예산 경합으로 오분류하지 않게
            try {
                Result result = once(jobId, seen, mode, budgetPhase);
                if (result.outcome() == Outcome.TERMINATED) {
                    noteCommittedTermination(clock.instant()); // 커밋이 끝난 뒤에만 센다
                }
                return result;
            } catch (RuntimeException e) {
                if ("55P03".equals(ClaimFailureClassifier.sqlStateOf(e))) {
                    // 락 대기 초과를 정상 경합으로만 본다(NOWAIT 은 쓰지 않는다). 예산 단계(종결의 예산 해제 직후)에서 난 것만 예산 락 경합이다. 표시는 지금 바로 읽는다
                    return Result.of(budgetPhase.get() ? Outcome.TERMINATION_BUDGET_LOCK_BUSY : Outcome.LOCK_BUSY);
                }
                last = e;
                boolean retriable = ClaimFailureClassifier.isConnectionFailure(e) && attempt < settings.maxRetries() && System.nanoTime() < deadline;
                if (!retriable) {
                    break;
                }
            }
        }
        Outcome failed = switch (mode) {
            case HOLD -> Outcome.HOLD_FAILED;
            case DELAY -> Outcome.DELAY_FAILED;
            case RECORD -> Outcome.RECORD_FAILED;
        };
        return new Result(failed, 0, 0, last == null ? null : last.getClass().getName(),
                last == null ? null : ClaimFailureClassifier.sqlStateOf(last));
    }

    /** R0~R2 를 하나의 새 트랜잭션에서 실행한다. 예외는 트랜잭션을 롤백하고 호출자에게 전파된다. */
    private Result once(UUID jobId, ClaimSeen seen, Mode mode, AtomicBoolean budgetPhase) {
        TransactionTemplate tx = new TransactionTemplate(tm);
        return tx.execute(status -> {
            repo.setLockTimeoutMs(settings.lockTimeoutMs());
            repo.setStatementTimeoutMs(settings.statementTimeoutMs());
            Optional<LockedJob> locked = repo.lockForFailureRecord(jobId); // R1: 이 락은 트랜잭션이 끝날 때까지 유지된다
            Result mismatch = judge(locked, seen);
            if (mismatch != null) {
                return mismatch;
            }
            LockedJob job = locked.get();
            Instant now = clock.instant(); // 락을 얻은 뒤 한 번 계산한다
            if (mode == Mode.HOLD || mode == Mode.DELAY) {
                long seconds = mode == Mode.HOLD ? settings.holdSeconds() : settings.delaySeconds();
                OffsetDateTime until = OffsetDateTime.ofInstant(now.plusSeconds(seconds), ZoneOffset.UTC);
                // seen(status·attempt·count)로 fencing 한다(newCount 가 아니다). greatest 라 더 먼 기존 시각은 줄지 않는다
                int rows = repo.holdVisibleTime(jobId, seen.status(), seen.attemptCount(), seen.claimFailureCount(), until, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
                if (rows != 1) {
                    return Result.of(Outcome.UPDATE_ZERO_UNDER_LOCK); // 락 아래의 0행은 불변식 위반
                }
                return new Result(mode == Mode.HOLD ? Outcome.HELD : Outcome.BUDGET_LOCK_DELAYED, job.claimFailureCount(), seconds, null, null);
            }
            int newCountIfFailed = job.claimFailureCount() + 1;
            if (settings.terminalEnabled() && newCountIfFailed >= 3) {
                if (!terminationCapReached(now)) {
                    return terminate(status, jobId, seen, job, now, budgetPhase);
                }
                // 속도 상한: 종결하지 않고 기존 비종결 기록으로 둔다(count 는 3 이상으로 남아 상한이 풀리면 다음 실패에서 종결 대상)
                Result recorded = recordOnly(jobId, seen, job, now);
                return recorded.outcome() == Outcome.RECORDED ? new Result(Outcome.TERMINATION_CAPPED, recorded.newCount(), recorded.backoffSeconds(), null, null) : recorded;
            }
            return recordOnly(jobId, seen, job, now);
        });
    }

    /** 종결 R2' 와 같은 트랜잭션의 예산 해제. 호출자의 트랜잭션 콜백 안에서만 부른다. */
    private Result terminate(org.springframework.transaction.TransactionStatus status, UUID jobId, ClaimSeen seen, LockedJob job, Instant now, AtomicBoolean budgetPhase) {
        OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        int rows = repo.terminateClaimFailed(jobId, seen.status(), seen.attemptCount(), seen.claimFailureCount(), nowOdt);
        if (rows != 1) {
            return Result.of(Outcome.UPDATE_ZERO_UNDER_LOCK); // 락 아래의 0행은 불변식 위반(아무것도 쓰지 않음)
        }
        if (job.reservedBudgetDate() != null) { // QUEUED attempt 0 뿐이다(ck_ai_reply_jobs_reservation). 날짜는 오늘이 아니라 작업이 쥔 날짜다
            budgetPhase.set(true); // 예산 행 락 대기 초과(55P03)를 작업 행 경합과 구분하는 표시. 예산 문장 직전에만 켠다
            int released = repo.budgetRelease(job.reservedBudgetDate());
            budgetPhase.set(false);
            if (released != 1) {
                status.setRollbackOnly(); // 작업 UPDATE 까지 되돌린다. 임의 보정·해제 금지
                return Result.of(Outcome.TERMINATION_BUDGET_MISMATCH);
            }
        }
        return new Result(Outcome.TERMINATED, job.claimFailureCount() + 1, 0, null, null);
    }

    /** 비종결 R2(count+1, 재선택 시각 연장). */
    private Result recordOnly(UUID jobId, ClaimSeen seen, LockedJob job, Instant now) {
        long backoff = settings.backoffSecondsFor(job.claimFailureCount());
        OffsetDateTime until = OffsetDateTime.ofInstant(now.plusSeconds(backoff), ZoneOffset.UTC);
        Optional<Integer> newCount = repo.recordClaimFailure(jobId, seen.status(), seen.attemptCount(), seen.claimFailureCount(), until,
                OffsetDateTime.ofInstant(now, ZoneOffset.UTC)); // R2
        return newCount.map(c -> new Result(Outcome.RECORDED, c, backoff, null, null))
                .orElseGet(() -> Result.of(Outcome.UPDATE_ZERO_UNDER_LOCK)); // 락 아래의 0행은 불변식 위반
    }

    /** R1 결과와 seen 을 비교해 정상 경합과 이상 상태를 구분한다. 진행해도 되면 null. */
    static Result judge(Optional<LockedJob> locked, ClaimSeen seen) {
        if (locked.isEmpty()) {
            return Result.of(Outcome.ROW_MISSING);
        }
        LockedJob job = locked.get();
        if (!"QUEUED".equals(job.status()) && !"RUNNING".equals(job.status())) {
            return Result.of(Outcome.NOT_RECORDABLE);
        }
        if (!job.status().equals(seen.status()) || job.attemptCount() != seen.attemptCount()) {
            return Result.of(Outcome.SUPERSEDED);
        }
        if (job.claimFailureCount() > seen.claimFailureCount()) {
            return Result.of(Outcome.ALREADY_RECORDED);
        }
        if (job.claimFailureCount() < seen.claimFailureCount()) {
            return Result.of(Outcome.COUNT_REGRESSED);
        }
        if (!Objects.equals(job.reservedBudgetDate(), seen.reservedBudgetDate())) {
            return Result.of(Outcome.RESERVATION_MISMATCH);
        }
        return null;
    }
}
