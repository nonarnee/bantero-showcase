package com.bantero.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

/** 부팅 설정 조합(CEO 2026-10-31). 설정 조합 검사이며 워커가 실제로 가동 중임을 보장하는 시험이 아니다. */
class AiSettingsTest {

    @Test
    @DisplayName("기본값: mode=off, 워커 꺼짐, 한도 30, 허용 목록 actor:nasa. 스케줄링하지 않는다")
    void defaults() {
        AiSettings s = AiSettings.from(new MockEnvironment());
        assertThat(s.mode()).isEqualTo(AiMode.OFF);
        assertThat(s.workerEnabled()).isFalse();
        assertThat(s.dailyLimit()).isEqualTo(30);
        assertThat(s.triggerSeedKeys()).isEqualTo(Set.of("actor:nasa"));
        assertThat(s.scheduling()).isFalse();
    }

    @Test
    @DisplayName("mode=stub + worker.enabled=true 는 통과한다(설정 조합이 맞다는 뜻일 뿐 워커 가동 보장은 아니다)")
    void stubWithWorkerEnabledPasses() {
        AiSettings s = AiSettings.from(new MockEnvironment().withProperty("bantero.ai.mode", "stub").withProperty("bantero.ai.worker.enabled", "true"));
        assertThat(s.scheduling()).isTrue();
    }

    @Test
    @DisplayName("mode≠off 인데 워커가 꺼져 있으면 부팅을 거절한다")
    void stubWithoutWorkerRejected() {
        assertThatThrownBy(() -> AiSettings.from(new MockEnvironment().withProperty("bantero.ai.mode", "stub")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("worker.enabled");
    }

    @Test
    @DisplayName("mode=off 이면 워커가 켜져 있어도 통과한다")
    void offWithWorkerEnabledPasses() {
        assertThat(AiSettings.from(new MockEnvironment().withProperty("bantero.ai.worker.enabled", "true")).scheduling()).isFalse();
    }

    @Test
    @DisplayName("잘못된 mode·worker.enabled·한도(0, 음수, 정수 아님)·빈 허용 목록은 거절한다")
    void invalidValuesRejected() {
        for (var p : new String[][] {
                {"bantero.ai.mode", "real"}, {"bantero.ai.mode", "STUB"}, {"bantero.ai.worker.enabled", "yes"},
                {"bantero.ai.daily-limit", "0"}, {"bantero.ai.daily-limit", "-1"}, {"bantero.ai.daily-limit", "abc"},
                {"bantero.ai.trigger-seed-keys", " , "}}) {
            assertThatThrownBy(() -> AiSettings.from(new MockEnvironment().withProperty(p[0], p[1])))
                    .as(p[0] + "=" + p[1]).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("컨텍스트 수준: 잘못된 조합이면 AiConfig 빈 생성에서 컨텍스트 시작이 실패하고, 올바른 조합이면 AiSettings 빈이 만들어진다")
    void contextFailsOnBadCombination() {
        var runner = new ApplicationContextRunner().withUserConfiguration(AiConfig.class);
        runner.withPropertyValues("bantero.ai.mode=stub").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("bantero.ai.daily-limit=0").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("bantero.ai.mode=stub", "bantero.ai.worker.enabled=true")
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(AiSettings.class));
    }
}
