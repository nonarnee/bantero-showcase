package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

/** 개발 사용자 제공자 가드 (계약 §7, CEO 2026-10-29). DB 없이 Environment 와 최소 컨텍스트로 시험한다. */
class DevUserGuardTest {

    private static final String DEV_ID = "00000000-0000-4000-8000-000000000001";

    private static MockEnvironment local(String serverAddress) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("local");
        if (serverAddress != null) {
            env.setProperty("server.address", serverAddress);
        }
        return env;
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.0.0.2", "127.1", "2130706433", "::1", "::ffff:127.0.0.1", " 127.0.0.1 "})
    @DisplayName("local 단독 + 숫자 루프백 server.address 면 통과")
    void passesOnLoopback(String address) {
        assertThatCode(() -> DevUserGuard.verify(local(address))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "192.168.0.5", "10.0.0.1", "[::1]", "face", "dead.beef", "example.com", "my-host", "", "   ", "localhost", "LOCALHOST"})
    @DisplayName("숫자 루프백이 아니거나(localhost 등 이름 포함, 계약 §7 개정 2026-11-25) 비어 있으면 거절")
    void rejectsNonLoopback(String address) {
        assertThatThrownBy(() -> DevUserGuard.verify(local(address))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("server.address 가 없으면(모든 인터페이스 바인딩) 거절")
    void rejectsMissingAddress() {
        assertThatThrownBy(() -> DevUserGuard.verify(local(null))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("local 과 다른 프로파일이 함께 켜지면 거절")
    void rejectsMultipleProfiles() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod", "local");
        env.setProperty("server.address", "127.0.0.1");
        assertThatThrownBy(() -> DevUserGuard.verify(env)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("local 이 아닌 프로파일이면 거절")
    void rejectsOtherProfile() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        env.setProperty("server.address", "127.0.0.1");
        assertThatThrownBy(() -> DevUserGuard.verify(env)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("active 가 비고 default 프로파일이 local 이면(spring.profiles.default=local) 단독이라 통과, default 에 다른 것이 섞이면 거절")
    void defaultProfilesAreEvaluated() {
        MockEnvironment ok = new MockEnvironment();
        ok.setDefaultProfiles("local");
        ok.setProperty("server.address", "127.0.0.1");
        assertThatCode(() -> DevUserGuard.verify(ok)).doesNotThrowAnyException();

        MockEnvironment mixed = new MockEnvironment();
        mixed.setDefaultProfiles("local", "prod");
        mixed.setProperty("server.address", "127.0.0.1");
        assertThatThrownBy(() -> DevUserGuard.verify(mixed)).isInstanceOf(IllegalStateException.class);

        MockEnvironment none = new MockEnvironment(); // 프로파일 없음: default 프로파일 'default'
        none.setProperty("server.address", "127.0.0.1");
        assertThatThrownBy(() -> DevUserGuard.verify(none)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("거절 메시지에 설정 값(주소, 사용자 ID)을 담지 않는다")
    void messagesDoNotLeakValues() {
        assertThatThrownBy(() -> DevUserGuard.verify(local("203.0.113.9")))
                .hasMessageNotContaining("203.0.113.9");
    }

    // --- 빈 생성: 가드를 통과하지 못하면 제공자 빈이 만들어지지 않는다 ---

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(UserConfigurations.of(DevCurrentUserProvider.class, SessionCurrentUserProvider.class));
    }

    @Test
    @DisplayName("local + 루프백 + 올바른 ID: 개발 사용자 제공자가 설정한 ID 를 돌려준다")
    void devProviderReturnsConfiguredId() {
        runner().withPropertyValues("spring.profiles.active=local", "server.address=127.0.0.1", "bantero.dev-user.id=" + DEV_ID)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed().hasSingleBean(CurrentUserProvider.class);
                    assertThat(ctx.getBean(CurrentUserProvider.class).currentActorId()).contains(UUID.fromString(DEV_ID));
                    assertThat(ctx).doesNotHaveBean(SessionCurrentUserProvider.class);
                });
    }

    @Test
    @DisplayName("local 이 아니면 익명 제공자만 만들어지고 사용자는 없다(fail-closed, 부팅은 허용)")
    void nonLocalIsAnonymous() {
        runner().withPropertyValues("spring.profiles.active=prod")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed().hasSingleBean(CurrentUserProvider.class).doesNotHaveBean(DevCurrentUserProvider.class);
                    assertThat(ctx.getBean(CurrentUserProvider.class).currentActorId()).isEmpty();
                });
    }

    @Test
    @DisplayName("local 이어도 공개 바인딩이면 부팅 실패(원인이 가드인지 메시지로 확인)")
    void failsOnPublicBinding() {
        runner().withPropertyValues("spring.profiles.active=local", "server.address=0.0.0.0", "bantero.dev-user.id=" + DEV_ID)
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().rootCause().hasMessageContaining("루프백"));
        runner().withPropertyValues("spring.profiles.active=local", "bantero.dev-user.id=" + DEV_ID)
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().rootCause().hasMessageContaining("루프백"));
    }

    @Test
    @DisplayName("local 과 다른 프로파일이 함께 켜지면 부팅 실패")
    void failsOnMixedProfiles() {
        runner().withPropertyValues("spring.profiles.active=prod,local", "server.address=127.0.0.1", "bantero.dev-user.id=" + DEV_ID)
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().rootCause().hasMessageContaining("단독"));
    }

    @Test
    @DisplayName("사용자 ID 가 없거나 UUID 형식이 아니면 부팅 실패(fail-fast)")
    void failsOnBadUserId() {
        runner().withPropertyValues("spring.profiles.active=local", "server.address=127.0.0.1")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner().withPropertyValues("spring.profiles.active=local", "server.address=127.0.0.1", "bantero.dev-user.id=not-a-uuid")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner().withPropertyValues("spring.profiles.active=local", "server.address=127.0.0.1", "bantero.dev-user.id=")
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().rootCause().hasMessageContaining("비어"));
    }
}
