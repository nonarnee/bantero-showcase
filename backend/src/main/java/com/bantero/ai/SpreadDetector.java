package com.bantero.ai;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 확산 검출(F4 설계 §3.3 ③). 같은 시그니처(예외 클래스, SQLState, phase)로 서로 다른 jobId 가 창 안에 임계 수 이상 실패하면 전역 결함으로 본다.
 * 작업에 귀속되는 실패만 넣는다. 1단계에는 backoff 가 없어 poison 이 같은 jobId 로 반복되므로 실효는 2단계 이후다.
 */
final class SpreadDetector {

    record Signature(ClaimPhase phase, String sqlState, String exceptionClass) {}

    private static final int MAX_SIGNATURES = 64;

    private final int threshold;
    private final Duration window;
    private final Map<Signature, Map<UUID, Instant>> seen = new HashMap<>();

    SpreadDetector(int threshold, Duration window) {
        this.threshold = threshold;
        this.window = window;
    }

    /** 기록하고, 임계에 도달해 승격해야 하면 true(그 시그니처의 기록은 비운다). */
    synchronized boolean record(Signature signature, UUID jobId, Instant now) {
        prune(now);
        if (seen.size() >= MAX_SIGNATURES && !seen.containsKey(signature)) {
            seen.clear(); // 메모리 상한: 오래된 것부터 정리했는데도 가득 차면 새로 시작한다
        }
        Map<UUID, Instant> jobs = seen.computeIfAbsent(signature, s -> new HashMap<>());
        jobs.put(jobId, now);
        if (jobs.size() >= threshold) {
            seen.remove(signature);
            return true;
        }
        return false;
    }

    synchronized void reset() {
        seen.clear();
    }

    private void prune(Instant now) {
        Instant cutoff = now.minus(window);
        seen.values().forEach(jobs -> jobs.values().removeIf(t -> t.isBefore(cutoff)));
        seen.values().removeIf(Map::isEmpty);
    }
}
