package com.bantero.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * claim 실패 로그의 유일한 출구(F4 설계 §9). 입력은 {@link ClaimClassification}(열거형·검증된 SQLState·클래스 이름·UUID)과 숫자·열거형뿐이다.
 * {@code Throwable} 과 자유 문자열을 받는 메서드가 없고 로그 호출에 예외 객체를 넘기지 않는다 — 예외 메시지·PostgreSQL Detail·바인딩 값·스택이 로그에 들어갈 길이 없다.
 * 같은 키의 반복 로그는 샘플링 주기마다 한 번만 남기고 억제된 횟수를 알린다(poison 이 폴링마다 다시 선택돼도 로그가 쌓이지 않게).
 */
final class ClaimFailureLogger {

    enum OpenReason { CONSECUTIVE_FAILURES, SCHEMA_FAULT, SPREAD, PROBE_FAILED }

    private static final Logger log = LoggerFactory.getLogger(ClaimFailureLogger.class);
    private static final int MAX_SAMPLER_KEYS = 256;

    private final Clock clock;
    private final Duration samplePeriod;
    private final Map<String, Sample> samples = new HashMap<>();

    private static final class Sample {
        Instant last;
        int suppressed;
    }

    ClaimFailureLogger(Clock clock, long samplePeriodMs) {
        this.clock = clock;
        this.samplePeriod = Duration.ofMillis(samplePeriodMs);
    }

    void claimFailure(ClaimClassification c) {
        switch (c.kind()) {
            case INTERRUPTED -> log.info("claim 중단(종료·취소 인터럽트): phase={}", c.phase());
            case JOB_SPECIFIC -> emit(false, key(c, c.jobId()), c);
            case SYSTEM, UNIDENTIFIED, COMMIT_UNKNOWN -> emit(c.schemaFault(), key(c, null), c);
            case BUDGET_INCONSISTENT, INVARIANT -> emit(true, key(c, c.jobId()), c);
        }
    }

    enum SkipReason { NOT_ATTRIBUTABLE, SYSTEM_SUSPECTED, NO_SEEN }

    /** 기록 성공. count 가 3 에 처음 도달하면 ERROR 1회, 그 밖에는 jobId 별 샘플링 WARN(종결·예약 해제는 3단계). */
    void recorded(UUID jobId, ClaimPhase phase, String status, int attempt, int newCount, long backoffSeconds) {
        if (newCount == 3) {
            log.error("claim 실패 3회 도달: jobId={} phase={} status={} attempt={} count={} backoffSeconds={} (종결 기능이 꺼져 있어 종결하지 않고 backoff 를 반복)",
                    jobId, phase, safe(status), attempt, newCount, backoffSeconds);
            return;
        }
        int suppressed = allow("rec|" + jobId);
        if (suppressed >= 0) {
            log.warn("claim 실패 기록: jobId={} phase={} status={} attempt={} count={} backoffSeconds={} suppressed={}",
                    jobId, phase, safe(status), attempt, newCount, backoffSeconds, suppressed);
        }
    }

    void recordOutcome(ClaimFailureRecorder.Outcome outcome, UUID jobId, ClaimPhase phase) {
        int suppressed = allow("out|" + outcome + "|" + jobId);
        if (suppressed < 0) {
            return;
        }
        switch (outcome) {
            case SUPERSEDED, ALREADY_RECORDED, LOCK_BUSY, NOT_RECORDABLE ->
                    log.info("claim 실패 기록 생략(정상 경합): outcome={} jobId={} phase={} suppressed={}", outcome, jobId, phase, suppressed);
            default -> log.error("claim 실패 기록 이상 상태(불변식 위반 신호, 서킷 비입력): outcome={} jobId={} phase={} suppressed={}", outcome, jobId, phase, suppressed);
        }
    }

    void recordFailed(UUID jobId, ClaimPhase phase, String exceptionClass, String sqlState) {
        int suppressed = allow("fail|" + jobId);
        if (suppressed >= 0) {
            log.warn("claim 실패 기록 자체 실패(서킷 입력): jobId={} phase={} exception={} sqlState={} suppressed={}", jobId, phase,
                    safeClass(exceptionClass), sqlState != null && sqlState.matches("[0-9A-Z]{5}") ? sqlState : null, suppressed);
        }
    }

    /** B 보류 성공. 작업별 샘플링 WARN(예산 정합성 문제는 운영자 조사 대상이라 INFO 로 두지 않는다). */
    void held(UUID jobId, ClaimPhase phase, String status, int attempt, long holdSeconds) {
        int suppressed = allow("held|" + jobId);
        if (suppressed >= 0) {
            log.warn("예산 정합성 문제로 작업 보류(가시 시각만 연기, 상태·시도·예약·예산 불변): jobId={} phase={} status={} attempt={} holdSeconds={} suppressed={}",
                    jobId, phase, safe(status), attempt, holdSeconds, suppressed);
        }
    }

    void holdOutcome(ClaimFailureRecorder.Outcome outcome, UUID jobId, ClaimPhase phase) {
        int suppressed = allow("hold|" + outcome + "|" + jobId);
        if (suppressed < 0) {
            return;
        }
        switch (outcome) {
            case SUPERSEDED, ALREADY_RECORDED, LOCK_BUSY, NOT_RECORDABLE ->
                    log.info("예산 정합성 보류 생략(정상 경합): outcome={} jobId={} phase={} suppressed={}", outcome, jobId, phase, suppressed);
            default -> log.error("예산 정합성 보류 이상 상태(불변식 위반 신호, 서킷 비입력): outcome={} jobId={} phase={} suppressed={}", outcome, jobId, phase, suppressed);
        }
    }

    void holdFailed(UUID jobId, ClaimPhase phase, String exceptionClass, String sqlState) {
        int suppressed = allow("holdfail|" + jobId);
        if (suppressed >= 0) {
            log.error("예산 정합성 보류 트랜잭션 자체 실패(서킷 입력, 같은 작업이 다시 선택될 수 있음): jobId={} phase={} exception={} sqlState={} suppressed={}", jobId, phase,
                    safeClass(exceptionClass), sqlState != null && sqlState.matches("[0-9A-Z]{5}") ? sqlState : null, suppressed);
        }
    }

    /** 종결 성공(F4 3b). ERROR: 되돌릴 수 없는 전이이므로 매번 남긴다(속도 상한 5건/10분이 건수를 제한한다). 본문·바인딩 값 없음. */
    void terminated(UUID jobId, ClaimPhase phase, String status, int attempt, int countBefore, boolean reservationReleased) {
        log.error("claim 실패 3회째 작업 종결(FAILED/CLAIM_FAILED): jobId={} phase={} status={} attempt={} countBefore={} reservationReleased={}",
                jobId, phase, safe(status), attempt, countBefore, reservationReleased);
    }

    /** 종결 속도 상한 도달: 종결하지 않고 비종결 기록만 했다. 창당 작업별 샘플링 ERROR. */
    void terminationCapped(UUID jobId, ClaimPhase phase, String status, int attempt, int newCount, long backoffSeconds) {
        int suppressed = allow("cap|" + jobId);
        if (suppressed >= 0) {
            log.error("종결 보류(인스턴스 속도 상한 {}건/{}분 도달): jobId={} phase={} status={} attempt={} count={} backoffSeconds={} suppressed={}",
                    ClaimFailureRecorder.TERMINATION_CAP, ClaimFailureRecorder.TERMINATION_WINDOW.toMinutes(), jobId, phase, safe(status), attempt, newCount, backoffSeconds, suppressed);
        }
    }

    /** 창 안 종결 수가 상한의 절반 이상. */
    void terminationRateHigh(int inWindow, int cap) {
        int suppressed = allow("ratehigh");
        if (suppressed >= 0) {
            log.warn("종결 속도 상승: 창 안 종결 수={} 상한={} suppressed={} (같은 시그니처의 연쇄 종결인지 확인)", inWindow, cap, suppressed);
        }
    }

    /** 종결의 예산 행 락 대기 초과. 정상 경합이라 INFO, count 불변. 3a 의 예산 정합성 문구와 구분한다. */
    void terminationBudgetLockBusy(UUID jobId, ClaimPhase phase) {
        int suppressed = allow("termlock|" + jobId);
        if (suppressed >= 0) {
            log.info("예산 락 경합(정상): 종결을 하지 않고 재선택을 늦춤: jobId={} phase={} suppressed={}", jobId, phase, suppressed);
        }
    }

    /** 종결의 예산 해제가 0행이라 전체 롤백했다. 3a 보류가 이어서 실행된다. */
    void terminationBudgetMismatch(UUID jobId, ClaimPhase phase, String status, int attempt, int count) {
        int suppressed = allow("termmis|" + jobId);
        if (suppressed >= 0) {
            log.error("종결의 예산 해제 불일치로 전체 롤백(작업·예산 불변, 3a 보류가 이어짐): jobId={} phase={} status={} attempt={} count={} suppressed={}",
                    jobId, phase, safe(status), attempt, count, suppressed);
        }
    }

    void budgetLockDelayed(UUID jobId, ClaimPhase phase, String status, int attempt, long delaySeconds) {
        int suppressed = allow("delayed|" + jobId);
        if (suppressed >= 0) {
            log.info("예산 락 경합으로 재선택 지연(가시 시각만, 상태·시도·count·예약·예산 불변): jobId={} phase={} status={} attempt={} delaySeconds={} suppressed={}",
                    jobId, phase, safe(status), attempt, delaySeconds, suppressed);
        }
    }

    void delayOutcome(ClaimFailureRecorder.Outcome outcome, UUID jobId, ClaimPhase phase) {
        int suppressed = allow("delay|" + outcome + "|" + jobId);
        if (suppressed < 0) {
            return;
        }
        switch (outcome) {
            case SUPERSEDED, ALREADY_RECORDED, LOCK_BUSY, NOT_RECORDABLE ->
                    log.info("예산 락 경합 지연 생략(정상 경합): outcome={} jobId={} phase={} suppressed={}", outcome, jobId, phase, suppressed);
            default -> log.error("예산 락 경합 지연 이상 상태(불변식 위반 신호, 서킷 비입력): outcome={} jobId={} phase={} suppressed={}", outcome, jobId, phase, suppressed);
        }
    }

    void delayFailed(UUID jobId, ClaimPhase phase, String exceptionClass, String sqlState) {
        int suppressed = allow("delayfail|" + jobId);
        if (suppressed >= 0) {
            log.error("예산 락 경합 지연 트랜잭션 자체 실패(서킷 입력, 같은 작업이 다시 선택될 수 있음): jobId={} phase={} exception={} sqlState={} suppressed={}", jobId, phase,
                    safeClass(exceptionClass), sqlState != null && sqlState.matches("[0-9A-Z]{5}") ? sqlState : null, suppressed);
        }
    }

    void recordSkipped(SkipReason reason, UUID jobId, ClaimPhase phase) {
        int suppressed = allow("skip|" + reason + "|" + jobId);
        if (suppressed >= 0) {
            log.info("claim 실패 기록 건너뜀: reason={} jobId={} phase={} suppressed={}", reason, jobId, phase, suppressed);
        }
    }

    private static String safe(String s) {
        return s != null && s.matches("[A-Z_]{1,16}") ? s : "?";
    }

    private static String safeClass(String s) {
        return s != null && s.matches("[\\w.$]{1,200}") ? s : "?";
    }

    void circuitOpened(OpenReason reason, long intervalMs, boolean enforced, ClaimPhase phase, UUID lastJobId) {
        log.error("서킷 open: reason={} intervalMs={} enforced={} phase={} lastJobId={}", reason, intervalMs, enforced, phase, lastJobId);
    }

    void circuitMaxInterval(long intervalMs) {
        log.error("서킷 open 간격이 상한에 도달: intervalMs={} (운영자 조사 필요)", intervalMs);
    }

    void circuitClosed() {
        log.info("서킷 closed: claim 이 정상 종료됨");
    }

    void probeFailed(String exceptionClass) {
        log.warn("half-open 연결 점검 실패: exception={}", exceptionClass == null || !exceptionClass.matches("[\\w.$]{1,200}") ? "?" : exceptionClass);
    }

    void spreadPromoted(SpreadDetector.Signature s, int jobs) {
        log.error("확산 검출로 전역 결함 승격: phase={} sqlState={} exception={} distinctJobs={}", s.phase(), s.sqlState(), s.exceptionClass(), jobs);
    }

    void suspectPoison(UUID jobId, int opens) {
        log.error("suspect poison: 서킷이 열릴 때 마지막 pick 이 같은 작업 jobId={} opens={} (자동 종결 없음, 운영자 조사)", jobId, opens);
    }

    private void emit(boolean error, String key, ClaimClassification c) {
        int suppressed = allow(key);
        if (suppressed < 0) {
            return;
        }
        if (error) {
            log.error("claim 실패: kind={} phase={} sqlState={} exception={} cause={} jobId={} suppressed={}",
                    c.kind(), c.phase(), c.sqlState(), c.exceptionClass(), c.rootClass(), c.jobId(), suppressed);
        } else {
            log.warn("claim 실패: kind={} phase={} sqlState={} exception={} cause={} jobId={} suppressed={}",
                    c.kind(), c.phase(), c.sqlState(), c.exceptionClass(), c.rootClass(), c.jobId(), suppressed);
        }
    }

    private static String key(ClaimClassification c, UUID jobId) {
        return c.kind() + "|" + c.phase() + "|" + c.sqlState() + "|" + c.exceptionClass() + "|" + jobId;
    }

    /** 이번에 남겨야 하면 지금까지 억제된 횟수(0 이상), 억제하면 -1. */
    private synchronized int allow(String key) {
        Instant now = clock.instant();
        if (samples.size() >= MAX_SAMPLER_KEYS && !samples.containsKey(key)) {
            samples.clear();
        }
        Sample s = samples.computeIfAbsent(key, k -> new Sample());
        if (s.last == null || !now.isBefore(s.last.plus(samplePeriod)) || now.isBefore(s.last)) {
            int suppressed = s.suppressed;
            s.last = now;
            s.suppressed = 0;
            return suppressed;
        }
        s.suppressed++;
        return -1;
    }
}
