package com.bantero.ai;

import com.bantero.ai.WorkerCircuitBreaker.Result;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.DoubleSupplier;

/**
 * F4 1단계 퍼사드: 분류 → 로그 → 서킷 → 확산 검출 → 알람을 묶어 {@link AiReplyWorker} 의 의존성을 하나로 만든다.
 * 스키마·작업 상태·예산을 쓰지 않는다. 작업별 오류는 로그만 남기고(재선택 방지는 2단계) 서킷에 영향을 주지 않는다.
 *
 * <p>서킷 입력은 claim 예외만이다. 모델 호출·완료 경로의 버그가 claim 서킷을 열지 않는다.
 */
public class ClaimFailureGuard {

    public enum Gate { PROCEED, BLOCKED }

    /** 작업별 실패 기록을 건너뛰는 이유. NONE 이면 기록한다. */
    public enum SkipReason { NONE, NOT_ATTRIBUTABLE, SYSTEM_SUSPECTED }

    /** 분류 결과와 기록 여부. */
    public record Decision(ClaimClassification classification, SkipReason skip) {}

    /** half-open 1단계 연결 점검(2초 타임아웃은 구현 쪽 책임). 실패하면 예외를 던진다. */
    @FunctionalInterface
    public interface ConnectionProbe {
        void check();
    }

    private static final int SUSPECT_POISON_OPENS = 3;
    private static final int MAX_SUSPECTS = 64;
    private static final Duration SUSPECT_TTL = Duration.ofHours(1);

    private final CircuitSettings settings;
    private final Clock clock;
    private final ConnectionProbe probe;
    private final WorkerCircuitBreaker breaker;
    private final SpreadDetector spread;
    private final ClaimFailureLogger logger;
    private final Map<UUID, Suspect> suspects = new HashMap<>();
    /** 서킷이 열렸거나 확산이 승격된 가장 최근 시각(시스템 결함 의심 창의 시작). */
    private volatile Instant lastSuspicionAt;

    private static final class Suspect {
        int opens;
        Instant lastSeen;
    }

    public ClaimFailureGuard(CircuitSettings settings, Clock clock, ConnectionProbe probe, DoubleSupplier jitter) {
        this.settings = settings;
        this.clock = clock;
        this.probe = probe;
        this.breaker = new WorkerCircuitBreaker(settings, jitter);
        this.spread = new SpreadDetector(settings.spreadJobs(), Duration.ofMillis(settings.spreadWindowMs()));
        this.logger = new ClaimFailureLogger(clock, settings.logSampleMs());
    }

    /** claim 직전. open 동안은 BLOCKED, 간격이 지나면 연결 점검 후 PROCEED(탐침 claim). enforce=false 면 항상 PROCEED. */
    public Gate beforeClaim() {
        if (!settings.enforce()) {
            return Gate.PROCEED;
        }
        Instant now = clock.instant();
        switch (breaker.gate(now)) {
            case BLOCKED:
                return Gate.BLOCKED;
            case PROBE:
                try {
                    probe.check();
                } catch (RuntimeException e) {
                    logger.probeFailed(e.getClass().getName());
                    apply(breaker.onProbeConnectionFailure(now), ClaimFailureLogger.OpenReason.PROBE_FAILED, null, null);
                    return Gate.BLOCKED;
                }
                return Gate.PROCEED;
            default:
                return Gate.PROCEED;
        }
    }

    /** claim 호출이 예외 없이 끝났다(Empty·Cleaned·Claimed 모두). */
    public void onClaimSuccess() {
        apply(breaker.onSuccess(clock.instant()), null, null, null);
    }

    /**
     * 분류·로그·서킷·확산 검출을 처리하고, 작업별 실패 기록(F4 2단계)을 해도 되는지 알려준다.
     * 서킷이 열려 있거나(막지 않는 모드 포함), 이번 실패로 확산이 승격됐거나, 열림·승격 후 확산 창(10분) 안이면 SYSTEM_SUSPECTED 로 기록을 건너뛴다.
     * 판정은 서킷·확산 상태를 모두 갱신한 <b>뒤의</b> 상태로 한다(실패 발생과 서킷 변경의 순서가 달라도 같은 결과).
     */
    public Decision onClaimFailure(ClaimFailure failure) {
        ClaimClassification c = ClaimFailureClassifier.classify(failure, Thread.currentThread().isInterrupted());
        logger.claimFailure(c);
        if (c.kind() == ClaimClassification.Kind.INTERRUPTED) {
            return new Decision(c, SkipReason.NOT_ATTRIBUTABLE);
        }
        Instant now = clock.instant();
        ClaimFailureLogger.OpenReason reason = c.schemaFault() ? ClaimFailureLogger.OpenReason.SCHEMA_FAULT : ClaimFailureLogger.OpenReason.CONSECUTIVE_FAILURES;
        apply(breaker.onFailure(c.feedsCircuit(), c.schemaFault(), now), reason, c.phase(), c.jobId());
        boolean promoted = false;
        if (c.attributable()) {
            SpreadDetector.Signature sig = new SpreadDetector.Signature(c.phase(), c.sqlState(), c.exceptionClass());
            if (spread.record(sig, c.jobId(), now)) {
                promoted = true;
                lastSuspicionAt = now;
                logger.spreadPromoted(sig, settings.spreadJobs());
                apply(breaker.forceOpen(now), ClaimFailureLogger.OpenReason.SPREAD, c.phase(), c.jobId());
            }
        }
        if (!c.attributable()) {
            return new Decision(c, SkipReason.NOT_ATTRIBUTABLE);
        }
        boolean suspected = promoted || breaker.state() != WorkerCircuitBreaker.State.CLOSED || withinSuspicionWindow(now);
        return new Decision(c, suspected ? SkipReason.SYSTEM_SUSPECTED : SkipReason.NONE);
    }

    private boolean withinSuspicionWindow(Instant now) {
        Instant last = lastSuspicionAt;
        return last != null && now.isBefore(last.plusMillis(settings.spreadWindowMs()));
    }

    /** 기록 결과를 로그로 남기고, 기록 트랜잭션 자체 실패는 서킷 입력으로 넘긴다(성공 보고는 하지 않는다 — 같은 폴링의 연속 카운터를 리셋하지 않는다). */
    void onRecordResult(UUID jobId, ClaimPhase phase, ClaimSeen seen, ClaimFailureRecorder.Result result) {
        switch (result.outcome()) {
            case RECORDED -> logger.recorded(jobId, phase, seen.status(), seen.attemptCount(), result.newCount(), result.backoffSeconds());
            case RECORD_FAILED -> {
                logger.recordFailed(jobId, phase, result.failedClass(), result.failedSqlState());
                apply(breaker.onFailure(true, false, clock.instant()), ClaimFailureLogger.OpenReason.CONSECUTIVE_FAILURES, phase, jobId);
            }
            case TERMINATED -> logger.terminated(jobId, phase, seen.status(), seen.attemptCount(), result.newCount() - 1, seen.reservedBudgetDate() != null);
            case TERMINATION_CAPPED -> logger.terminationCapped(jobId, phase, seen.status(), seen.attemptCount(), result.newCount(), result.backoffSeconds());
            case TERMINATION_BUDGET_LOCK_BUSY -> logger.terminationBudgetLockBusy(jobId, phase); // 정상 경합: 서킷 비입력, count 불변
            case TERMINATION_BUDGET_MISMATCH -> logger.terminationBudgetMismatch(jobId, phase, seen.status(), seen.attemptCount(), seen.claimFailureCount()); // ERROR, 서킷 비입력. 롤백됐으므로 count 는 관찰한 기존 값이다(증가한 값이 아니다)
            default -> logger.recordOutcome(result.outcome(), jobId, phase);
        }
    }

    /**
     * B 보류 결과를 로그로 남기고, 보류 트랜잭션 자체 실패는 서킷 입력으로 넘긴다(기록 실패와 같은 규칙, 성공 보고는 하지 않는다).
     * 정상 경합·이상 상태는 서킷 입력이 아니다. 보류가 실패하면 같은 작업이 다시 선택되므로 이 실패 신호가 유일한 방어선이다(무한 반복의 완전한 해소는 아니다).
     */
    void onHoldResult(UUID jobId, ClaimPhase phase, ClaimSeen seen, ClaimFailureRecorder.Result result) {
        switch (result.outcome()) {
            case HELD -> logger.held(jobId, phase, seen.status(), seen.attemptCount(), result.backoffSeconds());
            case HOLD_FAILED -> {
                logger.holdFailed(jobId, phase, result.failedClass(), result.failedSqlState());
                apply(breaker.onFailure(true, false, clock.instant()), ClaimFailureLogger.OpenReason.CONSECUTIVE_FAILURES, phase, jobId);
            }
            default -> logger.holdOutcome(result.outcome(), jobId, phase);
        }
    }

    /**
     * 예산 락 경합 지연(F4 3b) 결과를 로그로 남기고, 지연 트랜잭션 자체 실패는 서킷 입력으로 넘긴다(3a 의 보류 실패와 같은 규칙, 성공 보고는 하지 않는다).
     * 정상 경합(SUPERSEDED·ALREADY_RECORDED·NOT_RECORDABLE·LOCK_BUSY)과 지연 성공은 서킷 입력이 아니다. 0행 등 이상은 ERROR 만 남긴다.
     */
    void onDelayResult(UUID jobId, ClaimPhase phase, ClaimSeen seen, ClaimFailureRecorder.Result result) {
        switch (result.outcome()) {
            case BUDGET_LOCK_DELAYED -> logger.budgetLockDelayed(jobId, phase, seen.status(), seen.attemptCount(), result.backoffSeconds());
            case DELAY_FAILED -> {
                logger.delayFailed(jobId, phase, result.failedClass(), result.failedSqlState());
                apply(breaker.onFailure(true, false, clock.instant()), ClaimFailureLogger.OpenReason.CONSECUTIVE_FAILURES, phase, jobId);
            }
            default -> logger.delayOutcome(result.outcome(), jobId, phase);
        }
    }

    /** 시험이 공유 컨텍스트의 상태(서킷·확산·의심 창·suspect poison)를 모두 되돌린다. */
    void reset() {
        breaker.reset();
        spread.reset();
        lastSuspicionAt = null;
        synchronized (this) {
            suspects.clear();
        }
    }

    ClaimFailureLogger logger() {
        return logger;
    }

    /** 시험·진단용. */
    WorkerCircuitBreaker breaker() {
        return breaker;
    }

    private void apply(Result r, ClaimFailureLogger.OpenReason reason, ClaimPhase phase, UUID lastJobId) {
        switch (r.transition()) {
            case OPENED, REOPENED -> {
                lastSuspicionAt = clock.instant();
                logger.circuitOpened(reason, r.intervalMs(), settings.enforce(), phase, lastJobId);
                if (r.maxIntervalReached()) {
                    logger.circuitMaxInterval(r.intervalMs());
                }
                noteSuspect(lastJobId);
            }
            case CLOSED -> logger.circuitClosed();
            case NONE -> { }
        }
    }

    private synchronized void noteSuspect(UUID jobId) {
        if (jobId == null) {
            return;
        }
        Instant now = clock.instant();
        suspects.values().removeIf(s -> s.lastSeen.plus(SUSPECT_TTL).isBefore(now));
        if (suspects.size() >= MAX_SUSPECTS && !suspects.containsKey(jobId)) {
            suspects.clear();
        }
        Suspect s = suspects.computeIfAbsent(jobId, k -> new Suspect());
        s.opens++;
        s.lastSeen = now;
        if (s.opens >= SUSPECT_POISON_OPENS) {
            logger.suspectPoison(jobId, s.opens);
        }
    }
}
