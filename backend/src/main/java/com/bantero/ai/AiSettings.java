package com.bantero.ai;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.core.env.Environment;

/**
 * 3단계 AI 설정(계약 stage3-api-db.md §0.2, §4). 값이 잘못되면 부팅이 실패한다.
 *
 * <p>{@code mode≠off} 인데 {@code worker.enabled=false} 인 조합은 거절한다. 이 검사는 <b>설정 조합</b>만 본다.
 * {@code worker.enabled=true} 가 워커가 실제로 가동 중임을 뜻하지는 않는다(PR ② 에는 워커 코드가 없다).
 *
 * @param triggerSeedKeys 트리거가 되는 부모 작성자의 seed_key 허용 목록(D2)
 */
public record AiSettings(AiMode mode, boolean workerEnabled, int dailyLimit, Set<String> triggerSeedKeys) {

    static final String DEFAULT_TRIGGER_SEED_KEYS = "actor:nasa";
    static final int DEFAULT_DAILY_LIMIT = 30;

    public boolean scheduling() {
        return mode != AiMode.OFF;
    }

    public static AiSettings from(Environment env) {
        AiMode mode = AiMode.parse(env.getProperty("bantero.ai.mode", "off").trim());
        boolean worker = parseBoolean(env.getProperty("bantero.ai.worker.enabled", "false").trim());
        int limit = parseLimit(env.getProperty("bantero.ai.daily-limit", String.valueOf(DEFAULT_DAILY_LIMIT)).trim());
        Set<String> keys = Arrays.stream(env.getProperty("bantero.ai.trigger-seed-keys", DEFAULT_TRIGGER_SEED_KEYS).split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (keys.isEmpty()) {
            throw new IllegalStateException("bantero.ai.trigger-seed-keys 는 비어 있을 수 없어요.");
        }
        if (mode != AiMode.OFF && !worker) {
            throw new IllegalStateException("bantero.ai.mode 가 off 가 아니면 bantero.ai.worker.enabled=true 여야 해요(설정 조합 검사이며 워커 가동 보장이 아니에요).");
        }
        return new AiSettings(mode, worker, limit, keys);
    }

    private static boolean parseBoolean(String v) {
        return switch (v) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalStateException("bantero.ai.worker.enabled 는 true 또는 false 여야 해요.");
        };
    }

    private static int parseLimit(String v) {
        int n;
        try {
            n = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("bantero.ai.daily-limit 는 정수여야 해요.");
        }
        if (n <= 0) {
            throw new IllegalStateException("bantero.ai.daily-limit 는 1 이상이어야 해요.");
        }
        return n;
    }
}
