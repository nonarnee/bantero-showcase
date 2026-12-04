package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/** 모든 프로파일의 루프백 바인딩 가드(계약 §7 개정 2026-11-25). DB·컨텍스트 없이 Environment 로 판정만 시험한다. */
class LoopbackBindingGuardTest {

    /**
     * 루프백 판정만 보려고, local 이 아닌 프로파일의 부팅 가드(R6)가 요구하는 나머지 설정은 유효한 값으로 채운다(PR-1(b-1) 기대값 이관).
     * R6 항목 자체의 판정은 {@link NonLocalBootGuardTest} 가 맡는다.
     */
    private static MockEnvironment env(String address, String... activeProfiles) {
        MockEnvironment env = address == null ? NonLocalBootGuardTest.without("server.address") : NonLocalBootGuardTest.validNonLocal();
        env.setActiveProfiles(activeProfiles);
        if (address != null) {
            env.setProperty("server.address", address);
        }
        return env;
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1"})
    @DisplayName("비로컬 바인딩 주소 127.0.0.1 이면 프로파일 없음·default·비로컬 프로파일 모두 통과")
    void passesNumericLoopbackForAnyNonLocalProfile(String address) {
        assertThatCode(() -> LoopbackBindingGuard.verify(env(address))).doesNotThrowAnyException();
        assertThatCode(() -> LoopbackBindingGuard.verify(env(address, "default"))).doesNotThrowAnyException();
        assertThatCode(() -> LoopbackBindingGuard.verify(env(address, "prod"))).doesNotThrowAnyException();
        assertThatCode(() -> LoopbackBindingGuard.verify(env(address, "foo"))).doesNotThrowAnyException();
    }

    /**
     * PR-1(b-2)(CEO 결정 2026-12-03): 이 주소들은 루프백 검사는 통과하지만 비로컬에서는 거절된다. 신뢰 프록시가 127.0.0.1/32 하나라
     * 다른 루프백에 바인딩하면 프록시 접속이 신뢰 범위 밖이 되어 모든 요청 IP 가 프록시로 보인다(로그인 지연 IP 키 무력화). 이전에는 통과 사례였다(이관).
     */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.2", "127.1", "2130706433", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1", " 127.0.0.1 "})
    @DisplayName("127.0.0.1 이 아닌 숫자 루프백은 루프백 검사는 통과하지만 비로컬 가드가 server.address 이름만 담아 거절한다")
    void otherLoopbackRejectedForNonLocal(String address) {
        assertThat(DevUserGuard.isNumericLoopback(address)).isTrue();
        for (String[] profiles : new String[][] {{}, {"default"}, {"prod"}}) {
            assertThatThrownBy(() -> LoopbackBindingGuard.verify(env(address, profiles)))
                    .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("server.address 값이").hasMessageNotContaining(address.strip());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "LOCALHOST", "0.0.0.0", "0", "::", "0:0:0:0:0:0:0:0", "192.168.0.5", "10.0.0.1",
            "203.0.113.9", "[::1]", "::1%lo", "example.com", "my-host", "face", "dead.beef", "", "   "})
    @DisplayName("이름(localhost 포함)·와일드카드·비루프백·빈 값은 프로파일과 관계없이 거절")
    void rejectsNonNumericLoopbackForAnyProfile(String address) {
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(env(address))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(env(address, "prod"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(env(address, "local"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("server.address 가 없으면(모든 인터페이스 바인딩) 거절")
    void rejectsMissingAddress() {
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(env(null))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("local 단독 + 루프백은 통과, local 이 다른 프로파일과 함께면 DevUserGuard 규칙으로 거절")
    void localProfileRunsDevUserGuard() {
        assertThatCode(() -> LoopbackBindingGuard.verify(env("127.0.0.1", "local"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(env("127.0.0.1", "local", "prod")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("단독");
    }

    @Test
    @DisplayName("spring.profiles.default 로 local 이 켜져도 local 검증이 적용된다(우회 불가)")
    void defaultProfileLocalIsChecked() {
        MockEnvironment ok = env("127.0.0.1");
        ok.setDefaultProfiles("local");
        assertThatCode(() -> LoopbackBindingGuard.verify(ok)).doesNotThrowAnyException();

        MockEnvironment mixed = env("127.0.0.1");
        mixed.setDefaultProfiles("local", "prod");
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(mixed)).isInstanceOf(IllegalStateException.class).hasMessageContaining("단독");

        // active 가 있으면 default 는 무시된다(@Profile 판정과 같다). local 제공자도 만들어지지 않으므로 local 검증 대상이 아니다.
        MockEnvironment activeWins = env("127.0.0.1", "prod");
        activeWins.setDefaultProfiles("local");
        assertThatCode(() -> LoopbackBindingGuard.verify(activeWins)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("공통 판정은 DevUserGuard 와 같다: 숫자 루프백만 참, 이름은 거짓")
    void sharedJudgement() {
        assertThat(DevUserGuard.isNumericLoopback("127.0.0.1")).isTrue();
        assertThat(DevUserGuard.isNumericLoopback("::ffff:127.0.0.1")).isTrue();
        assertThat(DevUserGuard.isNumericLoopback("localhost")).isFalse();
        assertThat(DevUserGuard.isNumericLoopback(null)).isFalse();
        assertThatThrownBy(() -> DevUserGuard.verify(env("localhost", "local"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("검사 순서: 주소 위반은 비로컬 설정(R6)이 비어 있어도 주소 메시지로 거절된다(루프백 검사가 먼저)")
    void loopbackCheckedBeforeNonLocalGuard() {
        MockEnvironment bare = new MockEnvironment();
        bare.setProperty("server.address", "0.0.0.0");
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(bare)).isInstanceOf(IllegalStateException.class).hasMessageContaining("server.address");
        // 같은 빈 설정에 루프백 주소를 주면 이제 비로컬 가드가 거절한다(양성 대조: 비로컬 가드가 실제로 연결돼 있다).
        MockEnvironment loopbackOnly = new MockEnvironment();
        loopbackOnly.setProperty("server.address", "127.0.0.1");
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(loopbackOnly)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(NonLocalBootGuard.PUBLIC_URL);
        // local 이면 비로컬 가드를 돌리지 않는다(개발 흐름 보존).
        loopbackOnly.setActiveProfiles("local");
        loopbackOnly.setProperty("bantero.dev-user.id", "00000000-0000-4000-8000-000000000001");
        assertThatCode(() -> LoopbackBindingGuard.verify(loopbackOnly)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("거절 메시지에 설정 값을 담지 않는다")
    void messagesDoNotLeakValues() {
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(env("203.0.113.9", "prod"))).hasMessageNotContaining("203.0.113.9");
        assertThatThrownBy(() -> LoopbackBindingGuard.verify(env("zz-sentinel-host"))).hasMessageNotContaining("zz-sentinel-host");
    }
}
