package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.mock.env.MockEnvironment;

/**
 * local 이 아닌 프로파일의 부팅 가드(계약 §7 개정 R6, PR-1(b-1)). DB·컨텍스트 없이 Environment 로 판정만 시험한다.
 * 실제 부팅에서 DB 보다 먼저 거절하는지는 {@link LoopbackBindingGuardStartupTest} 가 맡는다.
 */
class NonLocalBootGuardTest {

    static final String PUBLIC_URL = "https://bantero.test";

    /** 유효한 비로컬 설정: 운영 기본값(application.properties, server.address 제외) + 시험용 공개 URL. 기본값 파일을 그대로 읽어 "기본값이 가드를 통과한다"도 함께 확인한다. */
    static MockEnvironment validNonLocal() {
        MockEnvironment env = new MockEnvironment();
        try {
            Properties defaults = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
            // server.address(127.0.0.1)도 넣는다: PR-1(b-2) 부터 비로컬 가드가 127.0.0.1 하나만 허용한다. LoopbackBindingGuardTest 는 사례별로 덮어쓰거나 지운다.
            defaults.stringPropertyNames().forEach(k -> env.setProperty(k, defaults.getProperty(k)));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        env.setProperty(NonLocalBootGuard.PUBLIC_URL, PUBLIC_URL);
        return env;
    }

    private static MockEnvironment with(String key, String value) {
        MockEnvironment env = validNonLocal();
        env.setProperty(key, value);
        return env;
    }

    static MockEnvironment without(String key) {
        MockEnvironment env = validNonLocal();
        env.getPropertySources().forEach(ps -> {
            if (ps instanceof org.springframework.core.env.MapPropertySource m) {
                m.getSource().remove(key);
            }
        });
        return env;
    }

    @Test
    @DisplayName("운영 기본값 + 공개 URL 이면 프로파일 없음·default·prod 모두 통과")
    void defaultsPass() {
        assertThatCode(() -> NonLocalBootGuard.verify(validNonLocal())).doesNotThrowAnyException();
        MockEnvironment prod = validNonLocal();
        prod.setActiveProfiles("prod");
        assertThatCode(() -> NonLocalBootGuard.verify(prod)).doesNotThrowAnyException();
        MockEnvironment def = validNonLocal();
        def.setActiveProfiles("default");
        assertThatCode(() -> NonLocalBootGuard.verify(def)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://bantero.test", "https://a.b-c.example", "https://xn--hy1bm6g.kr", "https://bantero.test:8443",
            "https://bantero.test:65535", "https://127.0.0.1"})
    @DisplayName("공개 URL: https + 소문자 호스트 + 선택 포트는 통과")
    void publicUrlAccepted(String url) {
        assertThatCode(() -> NonLocalBootGuard.verify(with(NonLocalBootGuard.PUBLIC_URL, url))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://bantero.test", "https://bantero.test/", "https://bantero.test/app", "https://bantero.test?x=1",
            "https://bantero.test#f", "https://user@bantero.test", "https://Bantero.test", "HTTPS://bantero.test", "https://",
            "https://bantero.test:0", "https://bantero.test:443", "https://bantero.test:65536", "https://bantero.test:99999", "https://-bad.test", "https://bad-.test",
            "https://bantero..test", "https://*.bantero.test", "https://[::1]", " https://bantero.test", "https://bantero.test ",
            "https://한글.kr", "bantero.test", "zz-sentinel-url"})
    @DisplayName("공개 URL: http·경로·후행 슬래시·쿼리·사용자 정보·대문자·잘못된 포트·이름 형식 오류는 거절하고 값을 메시지에 담지 않는다")
    void publicUrlRejected(String url) {
        assertThatThrownBy(() -> NonLocalBootGuard.verify(with(NonLocalBootGuard.PUBLIC_URL, url)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(NonLocalBootGuard.PUBLIC_URL)
                .hasMessageNotContaining("sentinel").hasMessageNotContaining("bantero.test:");
    }

    @Test
    @DisplayName("공개 URL 이 없거나 공백이면 거절")
    void publicUrlMissing() {
        assertThatThrownBy(() -> NonLocalBootGuard.verify(without(NonLocalBootGuard.PUBLIC_URL)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(NonLocalBootGuard.PUBLIC_URL);
        assertThatThrownBy(() -> NonLocalBootGuard.verify(with(NonLocalBootGuard.PUBLIC_URL, "   ")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(NonLocalBootGuard.PUBLIC_URL);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "server.address|::1",
            "server.address|127.0.0.2",
            "server.address|' 127.0.0.1'",
            "server.servlet.session.cookie.name|JSESSIONID",
            "server.servlet.session.cookie.name|'__Host-bantero_sid '",
            "server.servlet.session.cookie.name|bantero_sid",
            "server.servlet.session.cookie.secure|false",
            "server.servlet.session.cookie.secure|yes",
            "server.servlet.session.cookie.http-only|false",
            "server.servlet.session.cookie.same-site|none",
            "server.servlet.session.cookie.same-site|strict",
            "server.servlet.session.cookie.path|/api",
            "server.servlet.session.cookie.domain|bantero.test",
            "server.servlet.session.cookie.max-age|12h",
            "server.servlet.session.cookie.partitioned|true",
            "server.servlet.session.cookie.partitioned|false",
            "server.servlet.session.timeout|31m",
            "server.servlet.session.timeout|1801",
            "server.servlet.session.timeout|0",
            "server.servlet.session.timeout|-5m",
            "server.servlet.session.timeout|zz-sentinel",
            "server.servlet.session.persistent|true",
            "server.servlet.session.tracking-modes|cookie,url",
            "server.servlet.session.tracking-modes|url",
            "server.forward-headers-strategy|framework",
            "server.forward-headers-strategy|none",
            "server.tomcat.remoteip.internal-proxies|127\\.0\\.0\\.1",
            "server.tomcat.remoteip.internal-proxies|127.0.0.0/8",
            "server.tomcat.remoteip.internal-proxies|10.0.0.0/8, 127.0.0.1/32",
            "server.tomcat.remoteip.trusted-proxies|.*",
            "bantero.cors.allowed-origins|http://localhost:5173",
            "bantero.cors.allowed-origins[0]|http://localhost:5173",
            "bantero.dev-user.id|00000000-0000-4000-8000-000000000001",
            "bantero.dev-user.id|''",
    })
    @DisplayName("세션 쿠키·유휴 시간·영속화·추적 방식·프록시 신뢰·CORS·개발 사용자 설정이 요구값과 다르면 속성 이름으로 거절")
    void rejectsEachViolation(String key, String value) {
        String propertyName = key.replaceAll("\\[0\\]$", "").replaceAll("\\.id$", "");
        assertThatThrownBy(() -> NonLocalBootGuard.verify(with(key, value)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(propertyName)
                .hasMessageNotContaining("sentinel").hasMessageNotContaining("00000000-0000").hasMessageNotContaining("localhost:5173");
    }

    @ParameterizedTest
    @ValueSource(strings = {"server.address",
            "server.servlet.session.cookie.name", "server.servlet.session.cookie.secure", "server.servlet.session.cookie.http-only",
            "server.servlet.session.cookie.same-site", "server.servlet.session.cookie.path", "server.servlet.session.timeout",
            "server.servlet.session.persistent", "server.servlet.session.tracking-modes", "server.forward-headers-strategy",
            "server.tomcat.remoteip.internal-proxies"})
    @DisplayName("기본값 줄을 지우면(설정 누락) 거절: Boot·Tomcat 의 기본값(JSESSIONID, Secure 없음, 사설망 프록시 신뢰 등)으로 기동하지 않는다")
    void rejectsMissingDefault(String key) {
        assertThatThrownBy(() -> NonLocalBootGuard.verify(without(key))).isInstanceOf(IllegalStateException.class).hasMessageContaining(key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"30m", "1800", "PT30M", "20m", "1s"})
    @DisplayName("유휴 시간은 Boot 와 같은 해석(단위 없는 숫자는 초)으로 30분 이하면 통과")
    void acceptsEquivalentTimeouts(String value) {
        assertThatCode(() -> NonLocalBootGuard.verify(with("server.servlet.session.timeout", value))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("열거형 값(same-site, tracking-modes)은 대소문자를 가리지 않는다")
    void enumValuesIgnoreCase() {
        assertThatCode(() -> NonLocalBootGuard.verify(with("server.servlet.session.cookie.same-site", "Lax"))).doesNotThrowAnyException();
        assertThatCode(() -> NonLocalBootGuard.verify(with("server.servlet.session.tracking-modes", "COOKIE"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("해석할 수 없는 형식(맵 자리의 스칼라 값)은 바인딩 예외가 아니라 이름만 담은 거절로 바꾼다(값 비노출)")
    void bindFailureIsRejectedWithoutValue() {
        assertThatThrownBy(() -> NonLocalBootGuard.verify(with("bantero.dev-user", "zz-sentinel-scalar")))
                .isInstanceOf(IllegalStateException.class).hasNoCause()
                .hasMessageContaining("bantero.dev-user").hasMessageNotContaining("zz-sentinel");
    }

    @Test
    @DisplayName("환경변수 표기(SERVER_SERVLET_SESSION_COOKIE_SECURE 등)로 덮어쓴 최종 값도 본다")
    void environmentVariableOverridesAreChecked() {
        StandardEnvironment env = new StandardEnvironment();
        validNonLocal().getPropertySources().forEach(env.getPropertySources()::addLast);
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("SERVER_SERVLET_SESSION_COOKIE_SECURE", "false")));
        ConfigurationPropertySources.attach(env);
        assertThatThrownBy(() -> NonLocalBootGuard.verify(env)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("server.servlet.session.cookie.secure");

        StandardEnvironment devUser = new StandardEnvironment();
        validNonLocal().getPropertySources().forEach(devUser.getPropertySources()::addLast);
        devUser.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("BANTERO_DEVUSER_ID", "00000000-0000-4000-8000-000000000001")));
        ConfigurationPropertySources.attach(devUser);
        assertThatThrownBy(() -> NonLocalBootGuard.verify(devUser)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("bantero.dev-user");
    }
}
