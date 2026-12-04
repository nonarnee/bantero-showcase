package com.bantero.ai;

import java.time.Duration;
import java.time.Instant;
import java.util.function.DoubleSupplier;

/**
 * 시스템 오류 서킷(F4 설계 §7). 인스턴스 메모리 상태이며 스케줄러 스레드 하나가 쓰지만, 시험이 직접 부르므로 모든 메서드를 {@code synchronized} 로 둔다.
 * 시각은 호출자가 {@code Clock} 에서 넘긴다. 이 클래스는 claim 을 막을지 말지({@code enforce})를 모른다 — 상태만 관리한다.
 */
final class WorkerCircuitBreaker {

    enum State { CLOSED, OPEN, HALF_OPEN }

    enum Gate { PROCEED, PROBE, BLOCKED }

    enum Transition { NONE, OPENED, REOPENED, CLOSED }

    record Result(Transition transition, long intervalMs, boolean maxIntervalReached) {
        static final Result NONE = new Result(Transition.NONE, 0, false);
    }

    private final CircuitSettings settings;
    private final DoubleSupplier jitter; // [-1, 1)
    private State state = State.CLOSED;
    private int consecutive;
    private long intervalMs;
    private Instant openUntil;
    private Instant lastClosedAt;

    WorkerCircuitBreaker(CircuitSettings settings, DoubleSupplier jitter) {
        this.settings = settings;
        this.jitter = jitter;
    }

    /** claim 직전에 부른다. open 간격이 지났으면 PROBE(half-open). 시계가 크게 뒤로 가면 상한 이상 기다리지 않는다. */
    synchronized Gate gate(Instant now) {
        if (state == State.CLOSED) {
            return Gate.PROCEED;
        }
        if (state == State.OPEN && now.isBefore(openUntil)
                && Duration.between(now, openUntil).toMillis() <= settings.maxOpenMs() * 3 / 2) {
            return Gate.BLOCKED;
        }
        state = State.HALF_OPEN;
        return Gate.PROBE;
    }

    synchronized Result onSuccess(Instant now) {
        consecutive = 0;
        return state == State.CLOSED ? Result.NONE : close(now);
    }

    /**
     * claim 이 분류된 예외로 실패했다. {@code feedsCircuit} 이 아니면(작업별·예산·불변식) 서킷에는 영향이 없다.
     * 단 half-open 탐침이 시스템 오류 없이 끝났다면 닫는다. open 상태에서 들어온 실패(막지 않는 로그 전용 모드)는 다시 열지 않는다.
     */
    synchronized Result onFailure(boolean feedsCircuit, boolean immediate, Instant now) {
        if (state == State.OPEN) {
            return Result.NONE;
        }
        if (!feedsCircuit) {
            return state == State.HALF_OPEN ? close(now) : Result.NONE;
        }
        if (state == State.HALF_OPEN) {
            return open(now, true);
        }
        consecutive++;
        return immediate || consecutive >= settings.failureThreshold() ? open(now, false) : Result.NONE;
    }

    synchronized Result onProbeConnectionFailure(Instant now) {
        return open(now, true);
    }

    /** 확산 검출이 전역 결함으로 승격했다. */
    synchronized Result forceOpen(Instant now) {
        return state == State.OPEN ? Result.NONE : open(now, state == State.HALF_OPEN);
    }

    synchronized State state() {
        return state;
    }

    synchronized Instant openUntil() {
        return openUntil;
    }

    synchronized int consecutiveFailures() {
        return consecutive;
    }

    /** 시험이 공유 컨텍스트의 서킷 상태를 되돌린다. */
    synchronized void reset() {
        state = State.CLOSED;
        consecutive = 0;
        intervalMs = 0;
        openUntil = null;
        lastClosedAt = null;
    }

    private Result close(Instant now) {
        state = State.CLOSED;
        consecutive = 0;
        lastClosedAt = now;
        return new Result(Transition.CLOSED, intervalMs, false);
    }

    private Result open(Instant now, boolean fromProbe) {
        boolean recent = lastClosedAt != null && Duration.between(lastClosedAt, now).toMillis() < settings.resetQuietMs();
        intervalMs = (fromProbe || recent) && intervalMs > 0 ? Math.min(intervalMs * 2, settings.maxOpenMs()) : settings.baseOpenMs();
        long withJitter = Math.round(intervalMs * (1 + settings.jitterFraction() * jitter.getAsDouble()));
        openUntil = now.plusMillis(withJitter);
        state = State.OPEN;
        consecutive = 0;
        return new Result(fromProbe ? Transition.REOPENED : Transition.OPENED, intervalMs, intervalMs >= settings.maxOpenMs());
    }
}
