package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bantero.ai.AiWorkerSettings.StubScenario;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AiWorkerSettingsTest {

    private static AiWorkerSettings of(Map<String, String> props) {
        MockEnvironment env = new MockEnvironment();
        props.forEach(env::setProperty);
        return AiWorkerSettings.from(env);
    }

    @Test
    @DisplayName("기본값: 시도 한도 2, lease 90초, 호출 timeout 30초, K=2, 완료 예산 10초, 시나리오 reply")
    void defaults() {
        AiWorkerSettings s = of(Map.of());
        assertThat(s.maxAttempts()).isEqualTo(2);
        assertThat(s.leaseSeconds()).isEqualTo(90);
        assertThat(s.callTimeoutMs()).isEqualTo(30_000);
        assertThat(s.callThreads()).isEqualTo(2);
        assertThat(s.completionBudgetMs()).isEqualTo(10_000);
        assertThat(s.stubScenarios()).containsExactly(StubScenario.REPLY);
        assertThat(s.autoPoll()).isTrue();
    }

    @Test
    @DisplayName("기본 설정의 시간 예산 산술: 호출 timeout(30초) + 완료 예산(10초)이 lease(90초)보다 작다 — 설정값의 관계만 확인하며 실측한 시간 보장이 아니다")
    void defaultBudgetsFitInsideLease() {
        AiWorkerSettings s = of(Map.of());
        long worstCaseMs = s.callTimeoutMs() + s.completionBudgetMs();
        assertThat(worstCaseMs).isLessThan(s.leaseSeconds() * 1000L);
        assertThat(s.callTimeoutMs()).isEqualTo(30_000);
        assertThat(s.leaseSeconds()).isEqualTo(90);
    }

    @Test
    @DisplayName("RT-67: 시도 한도 등 양수 설정이 1 미만이거나 정수가 아니면 부팅을 거절한다")
    void rejectsInvalid() {
        for (String key : new String[] {"bantero.ai.max-attempts", "bantero.ai.lease-seconds", "bantero.ai.call-timeout-ms", "bantero.ai.call-threads"}) {
            assertThatThrownBy(() -> of(Map.of(key, "0"))).isInstanceOf(IllegalStateException.class).hasMessageContaining(key);
            assertThatThrownBy(() -> of(Map.of(key, "-1"))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> of(Map.of(key, "abc"))).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> of(Map.of("bantero.ai.transient-backoff-seconds", "-1"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> of(Map.of("bantero.ai.stub.scenario", "reply,unknown"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("시도별 stub 시나리오: 원소가 모자라면 마지막 값을 반복한다")
    void scenarioPerAttempt() {
        AiWorkerSettings s = of(Map.of("bantero.ai.stub.scenario", "transient, reply"));
        assertThat(s.scenarioFor(1)).isEqualTo(StubScenario.TRANSIENT);
        assertThat(s.scenarioFor(2)).isEqualTo(StubScenario.REPLY);
        assertThat(s.scenarioFor(5)).isEqualTo(StubScenario.REPLY);
        assertThat(of(Map.of("bantero.ai.stub.scenario", "permanent")).scenarioFor(3)).isEqualTo(StubScenario.PERMANENT);
    }
}
