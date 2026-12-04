package com.bantero.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

/**
 * F4 2단계 실패 기록 설정. 환경에서 읽는 값은 {@code bantero.ai.worker.claim-failure-record.enabled}(기본 true) 하나다(CEO 승인 2026-11-11).
 * false 면 1단계 동작 그대로다: claim 예외를 분류·로그·서킷에만 넘기고 작업 행을 쓰지 않는다(claim_failure_count·next_attempt_at·lease_until 불변).
 * 나머지 수치는 설계 확정값(§13)이며 바꾸려면 별도 결정이 필요하다.
 *
 * @param lockTimeoutMs     기록 트랜잭션의 lock_timeout(다른 트랜잭션이 행 락을 쥔 경우 이 시간까지만 기다리고 55P03 으로 실패해 LOCK_BUSY 로 끝낸다)
 * @param statementTimeoutMs 기록 문장의 statement_timeout. **lock_timeout 보다 커야 한다**: 같거나 작으면 문장 타임아웃(57014, 연결 계열로 재시도·서킷 입력)이 먼저 발동해
 *                          락 경합이 LOCK_BUSY(정상 경합)가 아니라 RECORD_FAILED 가 된다(PR #55 CTO 리뷰, 실제 PostgreSQL 에서 재현)
 * @param maxRetries        연결 계열 오류에 한한 재시도 횟수(최초 시도 제외)
 * @param retryDeadlineMs   재시도를 포함한 합계 상한(System.nanoTime 기준)
 * @param firstBackoffSeconds  claim_failure_count 가 0 일 때(첫 실패)의 대기
 * @param repeatBackoffSeconds count 가 1 이상일 때의 대기. 종결이 꺼져 있거나 속도 상한에 걸리면 3회 이후에도 종결하지 않고 이 값을 반복한다
 * @param terminalEnabled   {@code bantero.ai.worker.claim-failure-terminal.enabled}(기본 <b>false</b>, F4 3b). true 일 때만 3회째 실패를 {@code FAILED(CLAIM_FAILED)} 로 종결한다.
 *                          구현·병합은 운영 활성화 승인이 아니다
 */
public record ClaimFailureRecordSettings(boolean enabled, long lockTimeoutMs, long statementTimeoutMs, int maxRetries, long retryDeadlineMs,
                                         long firstBackoffSeconds, long repeatBackoffSeconds, boolean terminalEnabled) {

    private static final Logger log = LoggerFactory.getLogger(ClaimFailureRecordSettings.class);

    public ClaimFailureRecordSettings {
        if (statementTimeoutMs <= lockTimeoutMs) {
            throw new IllegalArgumentException("statementTimeoutMs 는 lockTimeoutMs 보다 커야 해요(락 대기 초과가 문장 타임아웃으로 바뀌지 않게).");
        }
        if (terminalEnabled && !enabled) {
            throw new IllegalArgumentException("claim-failure-terminal 은 claim-failure-record 가 켜져 있어야 해요.");
        }
    }

    /** 종결 플래그 없이(꺼짐) 만든다. 2단계·3a 의 기존 호출부와 시험이 그대로 쓴다. */
    public ClaimFailureRecordSettings(boolean enabled, long lockTimeoutMs, long statementTimeoutMs, int maxRetries, long retryDeadlineMs,
                                      long firstBackoffSeconds, long repeatBackoffSeconds) {
        this(enabled, lockTimeoutMs, statementTimeoutMs, maxRetries, retryDeadlineMs, firstBackoffSeconds, repeatBackoffSeconds, false);
    }

    public static ClaimFailureRecordSettings defaults(boolean enabled) {
        return new ClaimFailureRecordSettings(enabled, 2_000, 5_000, 2, 5_000, 60, 300, false);
    }

    /** 종결 플래그만 바꾼 사본(시험·구성용). */
    public ClaimFailureRecordSettings withTerminal(boolean terminal) {
        return new ClaimFailureRecordSettings(enabled, lockTimeoutMs, statementTimeoutMs, maxRetries, retryDeadlineMs, firstBackoffSeconds, repeatBackoffSeconds, terminal);
    }

    public static ClaimFailureRecordSettings from(Environment env) {
        boolean enabled = strictBoolean(env, "bantero.ai.worker.claim-failure-record.enabled", "true");
        boolean terminal = strictBoolean(env, "bantero.ai.worker.claim-failure-terminal.enabled", "false");
        if (terminal && !enabled) {
            throw new IllegalStateException("bantero.ai.worker.claim-failure-terminal.enabled=true 는 claim-failure-record.enabled=true 일 때만 쓸 수 있어요.");
        }
        if (terminal) {
            log.warn("bantero.ai.worker.claim-failure-terminal.enabled=true: claim 실패 3회째 작업을 FAILED(CLAIM_FAILED)로 종결하고 예약을 해제해요(되돌릴 수 없음, 인스턴스당 {}건/{}분 상한). 운영 활성화는 CEO 승인과 사전 점검(설계 §14.1) 뒤에만 해요.",
                    ClaimFailureRecorder.TERMINATION_CAP, ClaimFailureRecorder.TERMINATION_WINDOW.toMinutes());
        }
        if (!enabled) {
            log.warn("bantero.ai.worker.claim-failure-record.enabled=false: 작업별 claim 실패를 기록하지 않고 예산 정합성 문제 보류(F4 3a)도 하지 않아요(F4 1단계 동작). poison 작업이 매 폴링 맨 앞에서 다시 선택돼요.");
        }
        return defaults(enabled).withTerminal(terminal);
    }

    private static boolean strictBoolean(Environment env, String key, String defaultValue) {
        return switch (env.getProperty(key, defaultValue).trim()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalStateException(key + " 는 true 또는 false 여야 해요.");
        };
    }

    /** 예산 락 경합 뒤 재선택 지연(30초, 설계 §13 정정 이력). 설정으로 열지 않는 확정값이며 3a 의 1시간 보류({@link #holdSeconds})와 별개다. */
    long delaySeconds() {
        return DELAY_SECONDS;
    }

    private static final long DELAY_SECONDS = 30;

    /** B 보류(BUDGET_INCONSISTENT)의 최소 가시 지연(1시간, 설계 §13 #4). 설정으로 열지 않는 확정값이다. */
    long holdSeconds() {
        return HOLD_SECONDS;
    }

    private static final long HOLD_SECONDS = 3_600;

    long backoffSecondsFor(int currentCount) {
        return currentCount <= 0 ? firstBackoffSeconds : repeatBackoffSeconds;
    }
}
