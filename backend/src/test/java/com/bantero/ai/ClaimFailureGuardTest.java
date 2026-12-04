package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.ai.WorkerCircuitBreaker.State;
import com.bantero.support.MutableClock;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** RT-94(확산 검출·승격)과 가드의 enforce·탐침 동작. DB 없이 시계·예외를 직접 만든다. */
class ClaimFailureGuardTest {

    private static final Instant T0 = Instant.parse("2026-11-09T12:00:00Z");
    private final MutableClock clock = new MutableClock(T0);
    private final AtomicInteger probes = new AtomicInteger();
    private volatile boolean probeFails;

    private ClaimFailureGuard guard(boolean enforce) {
        return new ClaimFailureGuard(CircuitSettings.defaults(enforce), clock, () -> {
            probes.incrementAndGet();
            if (probeFails) {
                throw new IllegalStateException("db down");
            }
        }, () -> 0.0);
    }

    private static ClaimFailure jobFailure(UUID job, String sqlState) {
        return new ClaimFailure(ClaimPhase.MAP, job, new SQLException("r", sqlState));
    }

    private static ClaimFailure systemFailure() {
        return new ClaimFailure(ClaimPhase.PICK, null, new SQLException("r", "08006"));
    }

    @Test
    @DisplayName("확산: 같은 시그니처로 서로 다른 jobId 3개가 10분 안에 실패하면 서킷이 열린다")
    void spreadPromotesToCircuitOpen() {
        ClaimFailureGuard g = guard(true);
        g.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        g.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        assertThat(g.breaker().state()).isEqualTo(State.CLOSED);
        g.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        assertThat(g.breaker().state()).isEqualTo(State.OPEN);
        assertThat(g.beforeClaim()).isEqualTo(ClaimFailureGuard.Gate.BLOCKED);
    }

    @Test
    @DisplayName("확산이 아닌 경우: 같은 jobId 반복, 서로 다른 시그니처, 창(10분) 밖의 실패는 서킷을 열지 않는다 (poison 하나는 서킷을 열지 않는다)")
    void notSpread() {
        ClaimFailureGuard g = guard(true);
        UUID same = UUID.randomUUID();
        for (int i = 0; i < 30; i++) {
            g.onClaimFailure(jobFailure(same, "22001"));
        }
        g.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        g.onClaimFailure(jobFailure(UUID.randomUUID(), "23502")); // 다른 시그니처
        assertThat(g.breaker().state()).isEqualTo(State.CLOSED);

        ClaimFailureGuard g2 = guard(true);
        g2.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        g2.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        clock.set(T0.plusSeconds(601));
        g2.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        assertThat(g2.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("시스템 오류는 jobId 가 있어도 확산 검출에 들어가지 않는다 — 시스템 오류 3건은 확산이 아니라 연속 실패 규칙을 따른다")
    void systemFailuresAreNotAttributed() {
        ClaimFailureGuard g = guard(true);
        for (int i = 0; i < 3; i++) {
            g.onClaimFailure(new ClaimFailure(ClaimPhase.JOB_UPDATE, UUID.randomUUID(), new SQLException("r", "08006")));
        }
        assertThat(g.breaker().state()).isEqualTo(State.CLOSED);
        assertThat(g.breaker().consecutiveFailures()).isEqualTo(3);
    }

    @Test
    @DisplayName("시스템 오류 5회 연속이면 open, 막힌 동안 claim 호출 전에 BLOCKED, 간격 뒤 연결 점검(탐침)")
    void opensBlocksAndProbes() {
        ClaimFailureGuard g = guard(true);
        for (int i = 0; i < 5; i++) {
            assertThat(g.beforeClaim()).isEqualTo(ClaimFailureGuard.Gate.PROCEED);
            g.onClaimFailure(systemFailure());
        }
        assertThat(g.beforeClaim()).isEqualTo(ClaimFailureGuard.Gate.BLOCKED);
        assertThat(probes).hasValue(0);

        clock.set(T0.plusSeconds(30));
        probeFails = true;
        assertThat(g.beforeClaim()).as("연결 점검 실패면 claim 하지 않고 간격을 늘려 다시 연다").isEqualTo(ClaimFailureGuard.Gate.BLOCKED);
        assertThat(probes).hasValue(1);
        clock.set(T0.plusSeconds(89));
        assertThat(g.beforeClaim()).isEqualTo(ClaimFailureGuard.Gate.BLOCKED);
        assertThat(probes).as("새 간격(1분) 안에서는 점검하지 않는다").hasValue(1);

        clock.set(T0.plusSeconds(91));
        probeFails = false;
        assertThat(g.beforeClaim()).isEqualTo(ClaimFailureGuard.Gate.PROCEED);
        g.onClaimSuccess();
        assertThat(g.breaker().state()).isEqualTo(State.CLOSED);
    }

    private ClaimFailureGuard openedThenDue(ClaimFailureGuard g) {
        clock.set(T0); // 공유 시계를 되돌린다(앞선 케이스가 옮겨 놓았을 수 있다)
        for (int i = 0; i < 5; i++) {
            g.onClaimFailure(systemFailure());
        }
        assertThat(g.breaker().state()).isEqualTo(State.OPEN);
        clock.set(T0.plusSeconds(30)); // 간격(지터 0 → 30초) 경과
        return g;
    }

    @Test
    @DisplayName("half-open: 연결 점검이 통과해도 서킷은 닫히지 않는다 — 점검 직후 HALF_OPEN 이고, 탐침 claim 결과가 없으면 다음 폴링에 다시 점검한다")
    void probeSuccessAloneDoesNotClose() {
        ClaimFailureGuard g = openedThenDue(guard(true));
        assertThat(g.beforeClaim()).isEqualTo(ClaimFailureGuard.Gate.PROCEED);
        assertThat(probes).hasValue(1);
        assertThat(g.breaker().state()).isEqualTo(State.HALF_OPEN);
        assertThat(g.beforeClaim()).as("탐침 claim 이 없었으면 다시 점검").isEqualTo(ClaimFailureGuard.Gate.PROCEED);
        assertThat(probes).hasValue(2);
        assertThat(g.breaker().state()).isEqualTo(State.HALF_OPEN);
    }

    @Test
    @DisplayName("half-open 탐침 claim 결과 3종(가드 수준): 시스템 오류는 간격 2배(60초)로 재개방, 작업별 오류·불변식 위반은 닫힘")
    void halfOpenProbeOutcomes() {
        ClaimFailureGuard system = openedThenDue(guard(true));
        system.beforeClaim();
        system.onClaimFailure(systemFailure());
        assertThat(system.breaker().state()).isEqualTo(State.OPEN);
        assertThat(system.breaker().openUntil()).isEqualTo(T0.plusSeconds(30 + 60));

        ClaimFailureGuard jobSpecific = openedThenDue(guard(true));
        jobSpecific.beforeClaim();
        jobSpecific.onClaimFailure(jobFailure(UUID.randomUUID(), "22001"));
        assertThat(jobSpecific.breaker().state()).isEqualTo(State.CLOSED);

        ClaimFailureGuard invariant = openedThenDue(guard(true));
        invariant.beforeClaim();
        invariant.onClaimFailure(new ClaimFailure(ClaimPhase.JOB_UPDATE, UUID.randomUUID(), new ClaimInvariantException("0행")));
        assertThat(invariant.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("enforce=false: 상태 기계는 돌지만 claim 을 막지 않고 점검도 하지 않는다. 성공하면 닫힌다")
    void logOnlyModeNeverBlocks() {
        ClaimFailureGuard g = guard(false);
        for (int i = 0; i < 5; i++) {
            g.onClaimFailure(systemFailure());
        }
        assertThat(g.breaker().state()).isEqualTo(State.OPEN);
        assertThat(g.beforeClaim()).isEqualTo(ClaimFailureGuard.Gate.PROCEED);
        assertThat(probes).hasValue(0);
        g.onClaimSuccess();
        assertThat(g.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("인터럽트로 난 실패는 서킷 입력이 아니다")
    void interruptsAreIgnored() {
        ClaimFailureGuard g = guard(true);
        for (int i = 0; i < 10; i++) {
            g.onClaimFailure(new ClaimFailure(ClaimPhase.PICK, null, new RuntimeException(new InterruptedException())));
        }
        assertThat(g.breaker().state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("SQLState 42 는 한 번에 open")
    void schemaFaultOpensImmediately() {
        ClaimFailureGuard g = guard(true);
        g.onClaimFailure(new ClaimFailure(ClaimPhase.MAP, UUID.randomUUID(), new SQLException("r", "42703")));
        assertThat(g.breaker().state()).isEqualTo(State.OPEN);
    }

    @Test
    @DisplayName("예산 불일치·불변식 위반은 서킷을 열지 않는다")
    void budgetAndInvariantDoNotOpen() {
        ClaimFailureGuard g = guard(true);
        for (int i = 0; i < 20; i++) {
            g.onClaimFailure(new ClaimFailure(ClaimPhase.BUDGET_B, UUID.randomUUID(), new ClaimInvariantException("0행")));
            g.onClaimFailure(new ClaimFailure(ClaimPhase.JOB_UPDATE, UUID.randomUUID(), new ClaimInvariantException("0행")));
        }
        assertThat(g.breaker().state()).isEqualTo(State.CLOSED);
    }
}
