package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.bantero.BanteroApplication;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * 실제 SpringApplication 부팅에서 가드가 DataSource·Flyway 보다 먼저 거절하는지 확인한다(계약 §7 개정 2026-11-25).
 * DB 는 접속할 수 없는 주소(127.0.0.1:1)와 더미 비밀번호(센티널)를 쓴다. 위반 사례는 가드 메시지가 근본 원인이고 DB 관련 예외·로그가 없어야 한다.
 * 양성 대조: 같은 DB 설정에 허용 주소를 주면 가드를 지나 DB 오류로 실패한다(가드가 DB 보다 먼저라는 순서의 증거).
 * 거절 사례는 실제 애플리케이션({@link BanteroApplication}, 컴포넌트 스캔)으로 부팅해 가드가 실제로 등록돼 있음도 함께 확인한다.
 * 양성 대조는 시험 클래스패스의 시험용 구성(Testcontainers 등)이 스캔되지 않도록 최소 구성(자동 구성 + 가드·제공자)으로 부팅한다.
 */
@ExtendWith(OutputCaptureExtension.class)
class LoopbackBindingGuardStartupTest {

    private static final String DUMMY_PASSWORD = "ZZ_DUMMY_DB_PASSWORD_SENTINEL";
    private static final String DEV_ID = "00000000-0000-4000-8000-000000000001";
    /** local 이 아닌 프로파일의 부팅 가드(R6, PR-1(b-1))가 요구하는 공개 URL. 비로컬 양성 대조에만 준다. */
    private static final String PUBLIC_URL = "--bantero.public-url=https://bantero.test";
    private static final List<String> DB_ARGS = List.of(
            "--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/bantero_guard_test",
            "--spring.datasource.username=guard_test",
            "--spring.datasource.password=" + DUMMY_PASSWORD,
            "--spring.datasource.hikari.connection-timeout=2000",
            "--bantero.seed.on-startup=false");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({LoopbackBindingGuard.class, DevCurrentUserProvider.class, SessionCurrentUserProvider.class})
    static class MinimalApp {}

    private static String[] args(String... extra) {
        List<String> all = new ArrayList<>(DB_ARGS);
        all.addAll(List.of(extra));
        return all.toArray(String[]::new);
    }

    private static Throwable bootApp(StandardEnvironment env, String... extra) {
        SpringApplicationBuilder b = new SpringApplicationBuilder(BanteroApplication.class).web(WebApplicationType.NONE);
        if (env != null) {
            b.environment(env);
        }
        return catchThrowable(() -> b.run(args(extra)).close());
    }

    private static Throwable bootMinimal(String... extra) {
        return catchThrowable(() -> new SpringApplicationBuilder(MinimalApp.class).web(WebApplicationType.NONE).run(args(extra)).close());
    }

    private static StandardEnvironment withEnvironmentVariables(Map<String, Object> vars) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, vars));
        return env;
    }

    private static List<Throwable> chain(Throwable t) {
        List<Throwable> list = new ArrayList<>();
        for (Throwable c = t; c != null && !list.contains(c); c = c.getCause()) {
            list.add(c);
        }
        return list;
    }

    private static boolean isDbFailure(Throwable c) {
        String n = c.getClass().getName();
        return c instanceof SQLException || c instanceof java.net.ConnectException
                || n.contains("flyway") || n.contains("Flyway") || n.contains("Hikari") || n.contains("postgresql");
    }

    /** 가드가 근본 원인이고, DB 연결 시도(예외·로그)가 없으며, 출력과 예외에 센티널·입력값이 없다. */
    private static void assertGuardRejectedBeforeDb(Throwable t, CapturedOutput output, String expectedMessagePart, String... mustNotAppear) {
        assertThat(t).as("기동이 거절돼야 한다").isNotNull();
        Throwable root = chain(t).get(chain(t).size() - 1);
        assertThat(root).isInstanceOf(IllegalStateException.class);
        assertThat(root.getMessage()).contains(expectedMessagePart);
        assertThat(chain(t)).noneMatch(LoopbackBindingGuardStartupTest::isDbFailure);
        assertThat(output.getAll()).doesNotContain("HikariPool").doesNotContain("Flyway").doesNotContain(DUMMY_PASSWORD);
        for (Throwable c : chain(t)) {
            assertThat(String.valueOf(c.getMessage())).doesNotContain(DUMMY_PASSWORD);
            for (String v : mustNotAppear) {
                assertThat(String.valueOf(c.getMessage())).doesNotContain(v);
            }
        }
    }

    /** 가드를 지나 DB 단계에서 실패했다(양성 대조). */
    private static void assertPassedGuardAndFailedOnDb(Throwable t, CapturedOutput output) {
        assertThat(t).as("접속할 수 없는 DB 라 기동은 실패해야 한다").isNotNull();
        assertThat(chain(t)).anyMatch(LoopbackBindingGuardStartupTest::isDbFailure);
        assertThat(chain(t)).noneMatch(c -> String.valueOf(c.getMessage()).contains("루프백"));
        assertThat(output.getAll()).doesNotContain(DUMMY_PASSWORD);
        // 거절 사례의 "HikariPool·Flyway 로그 없음" 단언이 실제로 DB 시도를 감지할 수 있다는 대조(출력 감지기의 민감도)
        assertThat(output.getAll()).containsAnyOf("HikariPool", "Flyway");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "203.0.113.9", "localhost", "zz-sentinel-host"})
    @DisplayName("프로파일 없음 + 비루프백·와일드카드·이름 주소는 DB 연결 전에 거절(실제 애플리케이션 부팅)")
    void rejectsBeforeDbWithoutProfile(String address, CapturedOutput output) {
        // "::" 는 고정 안내 문구의 예시("::1")에 부분 문자열로 들어 있어 값 노출 검사에서 제외한다(다른 값은 검사).
        String[] leakCheck = "::".equals(address) ? new String[0] : new String[] {address};
        assertGuardRejectedBeforeDb(bootApp(null, "--server.address=" + address), output, "server.address", leakCheck);
    }

    @Test
    @DisplayName("명시적 빈 server.address 는 거절, server.address 누락(기본값 127.0.0.1)은 가드 통과(비로컬 필수 설정인 공개 URL 은 준다)")
    void emptyAddressRejectedButMissingUsesDefault(CapturedOutput output) {
        assertGuardRejectedBeforeDb(bootApp(null, "--server.address="), output, "server.address");
        assertPassedGuardAndFailedOnDb(bootMinimal(PUBLIC_URL), output);
    }

    @Test
    @DisplayName("명시적 빈 프로파일·default·비로컬 프로파일이어도 루프백 기본값 + 공개 URL 이면 익명으로 가드 통과, 와일드카드면 거절")
    void emptyOrNonLocalProfiles(CapturedOutput output) {
        // 거절 사례를 먼저 둔다: 출력 캡처는 메서드 단위라 양성 대조의 DB 로그가 뒤에 쌓인다.
        assertGuardRejectedBeforeDb(bootApp(null, "--spring.profiles.active=", "--server.address=0.0.0.0"), output, "server.address", "0.0.0.0");
        assertPassedGuardAndFailedOnDb(bootMinimal("--spring.profiles.active=", PUBLIC_URL), output);
        assertPassedGuardAndFailedOnDb(bootMinimal("--spring.profiles.active=default", PUBLIC_URL), output);
        assertPassedGuardAndFailedOnDb(bootMinimal("--spring.profiles.active=prod", PUBLIC_URL), output);
    }

    @Test
    @DisplayName("비로컬 부팅 가드(R6): 공개 URL 이 없으면 프로파일 없음·prod 모두 DB 연결 전에 거절(실제 애플리케이션 부팅)")
    void nonLocalGuardRejectsMissingPublicUrlBeforeDb(CapturedOutput output) {
        assertGuardRejectedBeforeDb(bootApp(null), output, "bantero.public-url");
        assertGuardRejectedBeforeDb(bootApp(null, "--spring.profiles.active=prod"), output, "bantero.public-url");
        assertGuardRejectedBeforeDb(bootApp(null, "--bantero.public-url=http://zz-sentinel-host"), output, "bantero.public-url", "zz-sentinel-host");
    }

    @Test
    @DisplayName("비로컬 부팅 가드(R6): 환경변수·명령행으로 덮어쓴 세션·프록시 보안 설정도 DB 연결 전에 거절한다(가드는 최종 값을 본다)")
    void nonLocalGuardChecksFinalValues(CapturedOutput output) {
        assertGuardRejectedBeforeDb(bootApp(withEnvironmentVariables(Map.of("SERVER_SERVLET_SESSION_COOKIE_SECURE", "false")), PUBLIC_URL),
                output, "server.servlet.session.cookie.secure");
        assertGuardRejectedBeforeDb(bootApp(null, PUBLIC_URL, "--server.tomcat.remoteip.internal-proxies=10.0.0.0/8"),
                output, "server.tomcat.remoteip.internal-proxies", "10.0.0.0/8");
        assertGuardRejectedBeforeDb(bootApp(null, PUBLIC_URL, "--bantero.dev-user.id=" + DEV_ID), output, "bantero.dev-user", DEV_ID);
    }

    @Test
    @DisplayName("local,prod 와 spring.profiles.default=local,prod 는 DB 연결 전에 '단독' 규칙으로 거절")
    void localCombinationsRejectedBeforeDb(CapturedOutput output) {
        assertGuardRejectedBeforeDb(bootApp(null, "--spring.profiles.active=local,prod", "--bantero.dev-user.id=" + DEV_ID), output, "단독");
        assertGuardRejectedBeforeDb(bootApp(null, "--spring.profiles.default=local,prod", "--bantero.dev-user.id=" + DEV_ID), output, "단독");
    }

    @Test
    @DisplayName("local 단독 + 루프백 + 더미 비밀번호: 가드를 지나 DB 단계에서 실패(양성 대조), spring.profiles.default=local 도 같다")
    void localAlonePassesGuard(CapturedOutput output) {
        assertGuardRejectedBeforeDb(bootApp(null, "--spring.profiles.active=local", "--server.address=0.0.0.0", "--bantero.dev-user.id=" + DEV_ID),
                output, "루프백", "0.0.0.0");
        assertPassedGuardAndFailedOnDb(bootMinimal("--spring.profiles.active=local", "--bantero.dev-user.id=" + DEV_ID), output);
        assertPassedGuardAndFailedOnDb(bootMinimal("--spring.profiles.default=local", "--bantero.dev-user.id=" + DEV_ID), output);
    }

    @Test
    @DisplayName("설정 우선순위: 환경변수 SERVER_ADDRESS 는 기본값을 이기고, 명령행 인자는 환경변수를 이긴다(가드는 최종 값을 본다)")
    void precedenceOfEnvironmentAndCommandLine(CapturedOutput output) {
        assertGuardRejectedBeforeDb(bootApp(withEnvironmentVariables(Map.of("SERVER_ADDRESS", "0.0.0.0"))), output, "server.address", "0.0.0.0");
        assertGuardRejectedBeforeDb(bootApp(withEnvironmentVariables(Map.of("SERVER_ADDRESS", ""))), output, "server.address");
        assertGuardRejectedBeforeDb(bootApp(withEnvironmentVariables(Map.of("SERVER_ADDRESS", "127.0.0.1")), "--server.address=0.0.0.0"),
                output, "server.address", "0.0.0.0");
    }

    @Test
    @DisplayName("lazy-initialization=true 여도 가드는 DB 연결 전에 거절한다")
    void lazyInitializationStillRejectsEarly(CapturedOutput output) {
        assertGuardRejectedBeforeDb(bootApp(null, "--spring.main.lazy-initialization=true", "--server.address=0.0.0.0"), output, "server.address", "0.0.0.0");
    }
}
