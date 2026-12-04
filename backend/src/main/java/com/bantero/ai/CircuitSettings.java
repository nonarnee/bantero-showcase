package com.bantero.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

/**
 * F4 1단계 서킷 설정. 수치는 CEO 확정 기본값(2026-10-31, F4 설계 §13 #5)이며 바꾸려면 별도 결정이 필요하다.
 * 환경에서 읽는 값은 {@code enforce} 하나다. 끄면 상태 기계와 로그는 그대로 돌고 claim 을 막지 않는다(로그 전용 롤백 스위치). 로그 전용에서도 open 상태와 알람("서킷 open … enforced=false")은 그대로 남는다.
 *
 * @param enforce          true 면 open 동안 claim 을 막는다(기본). false 면 "would open" 로그만 남긴다
 * @param failureThreshold 연속 K 회(시스템·식별 불가·COMMIT 불명)면 open
 * @param spreadJobs       같은 시그니처로 실패한 서로 다른 jobId 가 이 수 이상이면 전역 결함으로 승격
 */
public record CircuitSettings(boolean enforce, int failureThreshold, long baseOpenMs, long maxOpenMs, double jitterFraction,
                              long resetQuietMs, int spreadJobs, long spreadWindowMs, long logSampleMs) {

    public static CircuitSettings defaults(boolean enforce) {
        return new CircuitSettings(enforce, 5, 30_000, 900_000, 0.2, 300_000, 3, 600_000, 60_000);
    }

    private static final Logger log = LoggerFactory.getLogger(CircuitSettings.class);

    public static CircuitSettings from(Environment env) {
        String raw = env.getProperty("bantero.ai.worker.circuit.enforce", "true").trim();
        CircuitSettings settings = defaults(switch (raw) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalStateException("bantero.ai.worker.circuit.enforce 는 true 또는 false 여야 해요.");
        });
        if (!settings.enforce()) { // 오탐 서킷 장애 때 쓰는 운영 롤백 수단이라 거부하지 않고 부팅 때 눈에 띄게 남긴다
            log.warn("bantero.ai.worker.circuit.enforce=false: 서킷이 열려도 claim 을 막지 않는 관찰 전용 모드예요. 운영에서는 true(기본값)여야 해요.");
        }
        return settings;
    }
}
