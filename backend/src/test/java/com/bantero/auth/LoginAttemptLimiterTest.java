package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 로그인 실패 지연 단위 시험(CEO 결정 D, 결정 자료 §10.3 B'). */
class LoginAttemptLimiterTest {

    static final Instant T0 = Instant.parse("2026-12-03T00:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final LoginAttemptLimiter limiter = new LoginAttemptLimiter(clock);

    private boolean fail(String email, String ip) {
        return limiter.tryAcquire(email, ip).allowed(); // 허용된 시도는 이미 실패로 기록된다
    }

    @Test
    @DisplayName("쌍 키: 5회 실패까지 무지연, 6회째 실패 뒤 1초, 7회째 뒤 2초… 허용 시각 전 시도는 거절되고 계수하지 않는다")
    void pairDelaySequence() {
        for (int i = 0; i < 6; i++) {
            assertThat(fail("e@x.test", "203.0.113.1")).as("시도 %d", i + 1).isTrue();
        }
        assertThat(fail("e@x.test", "203.0.113.1")).as("6회 실패 뒤 1초 안").isFalse();
        assertThat(fail("e@x.test", "203.0.113.1")).as("거절은 계수 안 함").isFalse();
        clock.set(T0.plusSeconds(1));
        assertThat(fail("e@x.test", "203.0.113.1")).as("1초 뒤 허용(7회째 실패로 기록)").isTrue();
        clock.set(T0.plusSeconds(2));
        assertThat(fail("e@x.test", "203.0.113.1")).as("7회째 뒤 2초가 아직 안 됨").isFalse();
        clock.set(T0.plusSeconds(3));
        assertThat(fail("e@x.test", "203.0.113.1")).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"1,1", "2,2", "3,4", "6,32", "7,60", "8,60", "100,60"})
    @DisplayName("지연 간격: 1→2→4…초, 상한 60초")
    void delayCap(int overFree, long seconds) {
        assertThat(LoginAttemptLimiter.delayAfter(overFree)).isEqualTo(Duration.ofSeconds(seconds));
        assertThat(LoginAttemptLimiter.delayAfter(0)).isZero();
    }

    @Test
    @DisplayName("피해자 DoS 회귀: IP X 의 실패 100회는 같은 이메일의 IP Y 시도에 영향이 없다(이메일 단독 키 없음)")
    void otherIpUnaffected() {
        for (int i = 0; i < 100; i++) {
            clock.set(T0.plusSeconds(i * 61L));
            fail("victim@x.test", "203.0.113.9");
        }
        assertThat(fail("victim@x.test", "198.51.100.1")).isTrue();
    }

    @Test
    @DisplayName("IP 단독 키: 한 IP 가 서로 다른 이메일로 30회 실패하면 31회째 뒤로 지연, 다른 IP 는 무영향")
    void ipOnlyThreshold() {
        for (int i = 0; i < 31; i++) {
            assertThat(fail("u" + i + "@x.test", "203.0.113.50")).isTrue();
        }
        assertThat(fail("new@x.test", "203.0.113.50")).isFalse();
        assertThat(fail(null, "203.0.113.50")).as("정규화 실패도 IP 키로 판정").isFalse();
        assertThat(fail("new@x.test", "203.0.113.51")).isTrue();
    }

    @Test
    @DisplayName("성공하면 쌍 키는 초기화되고 IP 키는 그 시도의 예약만 되돌린다")
    void successResetsPair() {
        for (int i = 0; i < 5; i++) {
            fail("s@x.test", "203.0.113.2");
        }
        limiter.tryAcquire("s@x.test", "203.0.113.2").succeeded();
        assertThat(limiter.trackedPairs()).isZero();
        for (int i = 0; i < 6; i++) {
            assertThat(fail("s@x.test", "203.0.113.2")).isTrue();
        }
        assertThat(fail("s@x.test", "203.0.113.2")).isFalse();
    }

    @Test
    @DisplayName("마지막 실패 뒤 15분간 실패가 없으면 그 키는 초기화된다")
    void quietPeriodResets() {
        for (int i = 0; i < 6; i++) {
            fail("q@x.test", "203.0.113.3");
        }
        assertThat(fail("q@x.test", "203.0.113.3")).isFalse();
        clock.set(T0.plus(Duration.ofMinutes(15)));
        for (int i = 0; i < 6; i++) {
            assertThat(fail("q@x.test", "203.0.113.3")).isTrue();
        }
    }

    @Test
    @DisplayName("동시성(원자 판정): 같은 키로 동시에 64개를 보내도 허용(=비밀번호 평가)은 무지연 한도 5 + 1 = 6개 이하")
    void concurrentAttemptsAreBounded() throws Exception {
        int n = 64;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return fail("race@x.test", "203.0.113.4");
            }));
        }
        start.countDown();
        int allowed = 0;
        for (Future<Boolean> f : results) {
            allowed += f.get() ? 1 : 0;
        }
        pool.shutdown();
        assertThat(allowed).isEqualTo(LoginAttemptLimiter.PAIR_FREE_FAILURES + 1);
    }

    @Test
    @DisplayName("쌍 키 거절 시 IP 키의 예약은 되돌린다(거절은 계수하지 않음)")
    void pairRejectionReleasesIp() {
        for (int i = 0; i < 6; i++) {
            fail("p@x.test", "203.0.113.5");
        }
        for (int i = 0; i < 40; i++) {
            assertThat(fail("p@x.test", "203.0.113.5")).isFalse();
        }
        assertThat(fail("other@x.test", "203.0.113.5")).as("IP 는 6회만 계수됨").isTrue();
    }

    @Test
    @DisplayName("표 상한: 쌍 표를 10,000개 넘게 채워도 IP 표 항목은 밀려나지 않는다(표 분리)")
    void tablesAreSeparate() {
        for (int i = 0; i < 31; i++) {
            fail("ip" + i + "@x.test", "203.0.113.60");
        }
        assertThat(fail("z@x.test", "203.0.113.60")).isFalse();
        // 쌍 표만 넘치게: IP 400개 × 이메일 26개(IP 무지연 한도 30 미만) = 10,400 쌍, IP 표는 401개. 시계는 멈춰 둔다(지연 유지).
        for (int ip = 0; ip < 400; ip++) {
            for (int e = 0; e < 26; e++) {
                assertThat(fail("flood" + e + "@x.test", "198.18." + (ip / 250) + "." + (ip % 250))).isTrue();
            }
        }
        assertThat(limiter.trackedPairs()).isLessThanOrEqualTo(LoginAttemptLimiter.MAX_ENTRIES);
        assertThat(limiter.trackedIps()).isEqualTo(401);
        assertThat(fail("z@x.test", "203.0.113.60")).as("IP 지연 유지").isFalse();
    }

    @Test
    @DisplayName("되돌림(CTO F1): 마지막 실패 14분 뒤의 성공은 IP 키의 마지막 실패 시각을 늦추지 않는다 → 15분에 초기화돼 다시 30회 무지연")
    void successDoesNotExtendQuietPeriod() {
        for (int i = 0; i < 31; i++) {
            fail("r" + i + "@x.test", "203.0.113.70");
        }
        clock.set(T0.plus(Duration.ofMinutes(14)));
        LoginAttemptLimiter.Attempt ok = limiter.tryAcquire("ok@x.test", "203.0.113.70");
        assertThat(ok.allowed()).isTrue();
        ok.succeeded();
        clock.set(T0.plus(Duration.ofMinutes(15)));
        for (int i = 0; i < 31; i++) {
            assertThat(fail("s" + i + "@x.test", "203.0.113.70")).as("초기화 뒤 시도 %d", i + 1).isTrue();
        }
        assertThat(fail("t@x.test", "203.0.113.70")).isFalse();
    }

    @Test
    @DisplayName("되돌림(CTO F1): 예약 A 뒤 다른 시도 B 가 지연을 만들면, A 가 성공해 되돌려도 B 의 지연은 남는다(횟수만 하나 뺌)")
    void releaseKeepsOtherAttemptsDelay() {
        for (int i = 0; i < 29; i++) {
            fail("d" + i + "@x.test", "203.0.113.71");
        }
        LoginAttemptLimiter.Attempt a = limiter.tryAcquire("a@x.test", "203.0.113.71"); // 30회째(무지연)
        assertThat(a.allowed()).isTrue();
        assertThat(fail("b@x.test", "203.0.113.71")).as("31회째 실패 → 1초 지연").isTrue();
        a.succeeded();
        assertThat(fail("c@x.test", "203.0.113.71")).as("B 가 만든 지연 유지").isFalse();
        clock.set(T0.plusSeconds(1));
        assertThat(fail("c@x.test", "203.0.113.71")).as("횟수 30 + 1 = 31회째 → 다시 1초").isTrue();
        assertThat(fail("e@x.test", "203.0.113.71")).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "203.0.113.7|203.0.113.7",
            "::ffff:203.0.113.7|203.0.113.7",
            "2001:db8:1:2:3:4:5:6|v6:20010db800010002",
            "2001:db8:1:2:ffff:ffff:ffff:ffff|v6:20010db800010002",
            "not-an-ip|other:not-an-ip",
            "..:|other:..:"})
    @DisplayName("IP 키: IPv4 그대로, IPv4 매핑 IPv6 는 IPv4, IPv6 는 /64, 그 밖(16진수·콜론으로 시작하지 않는 값 포함)은 이름 조회 없이 문자열")
    void ipKeys(String remote, String key) {
        assertThat(LoginAttemptLimiter.ipKey(remote)).isEqualTo(key);
    }
}
