package com.bantero.ai;

import java.util.Arrays;
import java.util.List;
import org.springframework.core.env.Environment;

/**
 * ③-a 워커 설정(계약 stage3-api-db.md §4, §4.1). 값이 잘못되면 부팅이 실패한다. local 검증용이며 운영 사용을 승인하지 않았다(CEO 2026-11-01).
 *
 * @param maxAttempts      최초 실행을 포함한 총 시도 한도(기본 2 = 최초 1 + 재시도 1). 1 미만이면 부팅 거절
 * @param callTimeoutMs    모델 호출의 논리적 timeout(실제 호출 중단을 보장하지 않는다)
 * @param callThreads      호출용 스레드 수 K = 허가증 수. DB 를 쓰는 스레드는 스케줄러 하나뿐이다
 * @param completionBudgetMs 완료·재조회 시간 예산(보장값이 아니라 설계상 예산이다)
 * @param stubScenarios    시도 번호별 stub 시나리오(1회차 = 첫 원소, 원소가 모자라면 마지막 값을 반복)
 */
public record AiWorkerSettings(int maxAttempts, int leaseSeconds, long callTimeoutMs, int callThreads, long completionBudgetMs,
                               long transientBackoffSeconds, boolean autoPoll, long pollIntervalMs,
                               List<StubScenario> stubScenarios, long stubDelayMs) {

    public enum StubScenario { REPLY, SKIP, TRANSIENT, PERMANENT, DELAY }

    public static AiWorkerSettings from(Environment env) {
        return new AiWorkerSettings(
                positive(env, "bantero.ai.max-attempts", "2"),
                positive(env, "bantero.ai.lease-seconds", "90"),
                positive(env, "bantero.ai.call-timeout-ms", "30000"),
                positive(env, "bantero.ai.call-threads", "2"),
                positive(env, "bantero.ai.completion-budget-ms", "10000"),
                nonNegative(env, "bantero.ai.transient-backoff-seconds", "30"),
                Boolean.parseBoolean(env.getProperty("bantero.ai.worker.auto-poll", "true").trim()),
                positive(env, "bantero.ai.worker.poll-interval-ms", "2000"),
                scenarios(env.getProperty("bantero.ai.stub.scenario", "reply")),
                nonNegative(env, "bantero.ai.stub.delay-ms", "0"));
    }

    public StubScenario scenarioFor(int attempt) {
        return stubScenarios.get(Math.min(Math.max(attempt, 1), stubScenarios.size()) - 1);
    }

    private static List<StubScenario> scenarios(String raw) {
        List<StubScenario> list = Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).map(s -> {
            try {
                return StubScenario.valueOf(s.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("bantero.ai.stub.scenario 는 reply|skip|transient|permanent|delay 를 쉼표로 이은 값이어야 해요.");
            }
        }).toList();
        if (list.isEmpty()) {
            throw new IllegalStateException("bantero.ai.stub.scenario 는 비어 있을 수 없어요.");
        }
        return list;
    }

    private static int positive(Environment env, String key, String def) {
        long v = parse(env, key, def);
        if (v < 1 || v > Integer.MAX_VALUE) {
            throw new IllegalStateException(key + " 는 1 이상의 정수여야 해요.");
        }
        return (int) v;
    }

    private static long nonNegative(Environment env, String key, String def) {
        long v = parse(env, key, def);
        if (v < 0) {
            throw new IllegalStateException(key + " 는 0 이상이어야 해요.");
        }
        return v;
    }

    private static long parse(Environment env, String key, String def) {
        try {
            return Long.parseLong(env.getProperty(key, def).trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " 는 정수여야 해요.");
        }
    }
}
