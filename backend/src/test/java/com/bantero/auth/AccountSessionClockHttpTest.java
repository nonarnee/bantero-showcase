package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 시계·인코더를 바꿔 끼운 컨텍스트: 절대 만료 12시간(로그인 시각 기준), 지연 허용 시각의 경과, 구조 타이밍(요청마다 인코더 {@code matches} 횟수),
 * 로그 비노출(비밀번호·이메일·세션 ID).
 */
@Import(AccountSessionClockHttpTest.Beans.class)
@ExtendWith(OutputCaptureExtension.class)
class AccountSessionClockHttpTest extends AuthHttpSupport {

    static final Instant START = Instant.parse("2026-12-03T00:00:00Z");

    /** 실제 인코더에 위임하면서 matches 호출 수를 센다. */
    static final class CountingEncoder implements PasswordEncoder {
        final PasswordEncoder delegate = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        final AtomicInteger matches = new AtomicInteger();

        @Override
        public String encode(CharSequence raw) {
            return delegate.encode(raw);
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            matches.incrementAndGet();
            return delegate.matches(raw, encoded);
        }
    }

    @TestConfiguration
    static class Beans {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(START);
        }

        @Bean
        @Primary
        CountingEncoder countingEncoder() {
            return new CountingEncoder();
        }
    }

    @Autowired MutableClock clock;
    @Autowired CountingEncoder encoder;

    @Test
    @DisplayName("절대 만료: 로그인 뒤 12시간 직전까지는 유지(활동 중), 12시간이 되면 세션 무효화 → 401")
    void absoluteTimeout() throws Exception {
        clock.set(START);
        createAccount("abs@example.com");
        Session s = loginOk("abs@example.com");
        clock.set(START.plus(Duration.ofHours(12)).minusSeconds(1));
        assertThat(write(s).status()).isEqualTo(200);
        clock.set(START.plus(Duration.ofHours(12)));
        assertThat(write(s).status()).isEqualTo(401);
        clock.set(START);
        assertThat(write(s).status()).as("시계를 되돌려도 무효화된 세션은 살아나지 않는다").isEqualTo(401);
    }

    @Test
    @DisplayName("구조 타이밍: 없는 계정·틀린 비밀번호·72바이트 초과·성공은 인코더 matches 정확히 1회, 지연 중 요청은 0회(결정 자료 §10.3 생략 선택)")
    void encoderCalledOncePerEvaluatedAttempt() throws Exception {
        clock.set(START);
        createAccount("timing@example.com");
        assertMatches(1, () -> login("nobody@example.com", PASSWORD));
        assertMatches(1, () -> login("timing@example.com", "wrong"));
        assertMatches(1, () -> login("timing@example.com", "a".repeat(73)));
        assertMatches(1, () -> login("비아스키@example.com", PASSWORD));
        assertMatches(1, () -> login("timing@example.com", PASSWORD));
        for (int i = 0; i < 6; i++) {
            login("timing@example.com", "wrong");
        }
        assertMatches(0, () -> login("timing@example.com", PASSWORD)); // 허용 시각 전
        clock.set(START.plusSeconds(2));
        assertMatches(1, () -> login("timing@example.com", PASSWORD)); // 허용 시각이 지나면 평가하고 성공
    }

    @Test
    @DisplayName("지연(결정 D): 같은 IP·이메일 6회 실패 뒤 허용 시각 전에는 올바른 비밀번호도 401. 다른 IP 의 피해자는 즉시 200(이메일 단독 차단 없음)")
    void delayIsPerEmailAndIp() throws Exception {
        clock.set(START); // 시계를 멈춰 1초 지연 안에서 판정한다(실시계면 정지·GC 로 흔들릴 수 있음)
        createAccount("victim@example.com");
        for (int i = 0; i < 6; i++) {
            assertThat(code(loginFrom("203.0.113.10", "victim@example.com", "wrong"))).isEqualTo("LOGIN_FAILED");
        }
        assertThat(code(loginFrom("203.0.113.10", "victim@example.com", PASSWORD))).isEqualTo("LOGIN_FAILED");
        assertThat(loginFrom("198.51.100.20", "victim@example.com", PASSWORD).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("지연 뒤 허용 시각이 지나면 올바른 비밀번호는 성공한다(잠금 아님), 성공하면 쌍 카운터 초기화")
    void delayIsNotLockout() throws Exception {
        clock.set(START);
        createAccount("wait@example.com");
        for (int i = 0; i < 7; i++) {
            login("wait@example.com", "wrong");
        }
        assertThat(code(login("wait@example.com", PASSWORD))).isEqualTo("LOGIN_FAILED");
        clock.set(START.plusSeconds(3));
        assertThat(login("wait@example.com", PASSWORD).status()).isEqualTo(200);
        assertThat(login("wait@example.com", "wrong").status()).isEqualTo(401);
        assertThat(login("wait@example.com", PASSWORD).status()).as("초기화돼 다시 5회까지 무지연").isEqualTo(200);
    }

    @Test
    @DisplayName("로그 비노출(게이트 10): 로그인 성공·실패·로그아웃의 로그에 비밀번호·이메일·세션 ID·CSRF 토큰이 없다")
    void noSecretsInLogs(CapturedOutput output) throws Exception {
        clock.set(START);
        createAccount("zz-log-sentinel@example.com", "zz-log-sentinel@example.com", "zz-pw-sentinel-123");
        login("zz-log-sentinel@example.com", "zz-wrong-sentinel");
        login("zz-missing-sentinel@example.com", "zz-pw-sentinel-123");
        Session s = session(login("zz-log-sentinel@example.com", "zz-pw-sentinel-123"));
        write(s);
        send("POST", AuthPaths.LOGOUT, s.sid(), s.token());
        assertThat(output.getAll()).doesNotContain("zz-log-sentinel").doesNotContain("zz-pw-sentinel").doesNotContain("zz-wrong-sentinel")
                .doesNotContain("zz-missing-sentinel").doesNotContain(s.sid()).doesNotContain(s.token());
    }

    private void assertMatches(int expected, ThrowingSupplier call) throws Exception {
        int before = encoder.matches.get();
        call.get();
        assertThat(encoder.matches.get() - before).isEqualTo(expected);
    }

    @FunctionalInterface
    interface ThrowingSupplier {
        Object get() throws Exception;
    }
}
