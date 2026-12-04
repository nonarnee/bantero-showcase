package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.ai.WorkerCircuitBreaker.Gate;
import com.bantero.ai.WorkerCircuitBreaker.State;
import com.bantero.ai.WorkerCircuitBreaker.Transition;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** RT-93: 서킷 상태 기계(시계 직접 제어, 지터 고정). */
class WorkerCircuitBreakerTest {

    private static final Instant T0 = Instant.parse("2026-11-09T12:00:00Z");
    private final CircuitSettings s = CircuitSettings.defaults(true);
    private double jitter = 0.0;
    private final WorkerCircuitBreaker b = new WorkerCircuitBreaker(s, () -> jitter);

    private void failTimes(int n, Instant at) {
        for (int i = 0; i < n; i++) {
            b.onFailure(true, false, at);
        }
    }

    @Test
    @DisplayName("연속 5회에서 open, 4회까지는 closed. 같은 jobId 반복이어도 센다(서로 다른 jobId 요건 없음)")
    void opensAtFifthConsecutive() {
        failTimes(4, T0);
        assertThat(b.state()).isEqualTo(State.CLOSED);
        assertThat(b.onFailure(true, false, T0).transition()).isEqualTo(Transition.OPENED);
        assertThat(b.state()).isEqualTo(State.OPEN);
    }

    @Test
    @DisplayName("성공 1회가 카운터를 0 으로 되돌린다")
    void successResetsCounter() {
        failTimes(4, T0);
        b.onSuccess(T0);
        failTimes(4, T0);
        assertThat(b.state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("서킷 입력이 아닌 실패(작업별·예산·불변식)는 카운트하지 않는다")
    void nonCircuitFailuresIgnored() {
        for (int i = 0; i < 20; i++) {
            b.onFailure(false, false, T0);
        }
        assertThat(b.state()).isEqualTo(State.CLOSED);
        assertThat(b.consecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("스키마 결함(immediate)은 한 번에 open")
    void immediateOpen() {
        assertThat(b.onFailure(true, true, T0).transition()).isEqualTo(Transition.OPENED);
    }

    @Test
    @DisplayName("open 간격 30초 → 막힘 → 간격 후 PROBE. 탐침 실패마다 간격이 2배(1분, 2분 …)로 늘고 15분에서 멈춘다")
    void intervalsDoubleAndCap() {
        failTimes(5, T0);
        assertThat(b.gate(T0.plusSeconds(29))).isEqualTo(Gate.BLOCKED);
        Instant t = T0.plusSeconds(30);
        assertThat(b.gate(t)).isEqualTo(Gate.PROBE);
        long expected = 30;
        for (int i = 0; i < 8; i++) {
            var r = b.onProbeConnectionFailure(t);
            expected = Math.min(expected * 2, 900);
            assertThat(r.transition()).isEqualTo(Transition.REOPENED);
            assertThat(r.intervalMs()).isEqualTo(expected * 1000);
            assertThat(b.gate(t.plusSeconds(expected - 1))).isEqualTo(Gate.BLOCKED);
            t = t.plusSeconds(expected);
            assertThat(b.gate(t)).isEqualTo(Gate.PROBE);
        }
        var capped = b.onProbeConnectionFailure(t);
        assertThat(capped.intervalMs()).isEqualTo(900_000);
        assertThat(capped.maxIntervalReached()).isTrue();
    }

    @Test
    @DisplayName("half-open 탐침 claim 이 시스템 오류로 실패하면 재개방, 시스템 오류 없이 끝나면 닫힌다")
    void halfOpenOutcomes() {
        failTimes(5, T0);
        b.gate(T0.plusSeconds(30));
        assertThat(b.onFailure(true, false, T0.plusSeconds(30)).transition()).isEqualTo(Transition.REOPENED);

        Instant later = T0.plusSeconds(100);
        assertThat(b.gate(later)).isEqualTo(Gate.PROBE);
        assertThat(b.onFailure(false, false, later).transition()).as("작업별 오류로 끝난 탐침은 닫는다").isEqualTo(Transition.CLOSED);
        assertThat(b.state()).isEqualTo(State.CLOSED);

        failTimes(5, later);
        b.gate(later.plusSeconds(200));
        assertThat(b.onSuccess(later.plusSeconds(200)).transition()).isEqualTo(Transition.CLOSED);
    }

    @Test
    @DisplayName("닫힌 뒤 5분간 재개방이 없으면 간격이 30초로 초기화, 5분 안에 다시 열리면 이어서 늘어난다")
    void intervalResetAfterQuietPeriod() {
        failTimes(5, T0);
        b.gate(T0.plusSeconds(30));
        b.onSuccess(T0.plusSeconds(31)); // closed
        assertThat(openInterval(T0.plusSeconds(60))).as("5분 안 재개방은 2배").isEqualTo(60_000);
        b.gate(T0.plusSeconds(200));
        b.onSuccess(T0.plusSeconds(201));
        assertThat(openInterval(T0.plusSeconds(201 + 301))).as("5분 넘게 조용했으면 초기화").isEqualTo(30_000);
    }

    private long openInterval(Instant at) {
        for (int i = 0; i < 5; i++) {
            var r = b.onFailure(true, false, at);
            if (r.transition() == Transition.OPENED) {
                return r.intervalMs();
            }
        }
        throw new AssertionError("열리지 않았다");
    }

    @Test
    @DisplayName("지터 ±20%: open 시각이 간격의 0.8~1.2배 안에 있다")
    void jitterBounds() {
        jitter = 1.0;
        failTimes(5, T0);
        assertThat(Duration.between(T0, b.openUntil())).isEqualTo(Duration.ofMillis(36_000));
        b.reset();
        jitter = -1.0;
        failTimes(5, T0);
        assertThat(Duration.between(T0, b.openUntil())).isEqualTo(Duration.ofMillis(24_000));
    }

    @Test
    @DisplayName("시계가 크게 뒤로 가도 상한(15분)의 1.5배를 넘게 막지 않는다")
    void clockSkewDoesNotBlockForever() {
        failTimes(5, T0);
        assertThat(b.gate(T0.minus(Duration.ofHours(2)))).isEqualTo(Gate.PROBE);
    }

    @Test
    @DisplayName("open 상태에서 들어온 실패(막지 않는 로그 전용 모드)는 다시 열지 않는다. 확산 승격은 이미 open 이면 무시")
    void openStateIgnoresFurtherFailures() {
        failTimes(5, T0);
        Instant until = b.openUntil();
        failTimes(20, T0.plusSeconds(1));
        assertThat(b.openUntil()).isEqualTo(until);
        assertThat(b.forceOpen(T0).transition()).isEqualTo(Transition.NONE);
    }
}
