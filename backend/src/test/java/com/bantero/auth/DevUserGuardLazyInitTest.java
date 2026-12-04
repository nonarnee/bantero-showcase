package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** spring.main.lazy-initialization=true 는 SpringApplication 수준 설정이라 ApplicationContextRunner 로는 재현되지 않는다. */
class DevUserGuardLazyInitTest {

    @Configuration
    @Import({DevCurrentUserProvider.class, SessionCurrentUserProvider.class})
    static class Config {}

    @Test
    @DisplayName("lazy-initialization=true 여도 공개 바인딩이면 부팅 때 실패한다(첫 주입까지 미루지 않는다)")
    void guardRunsAtStartupEvenWhenLazy() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(Config.class)
                        .web(WebApplicationType.NONE)
                        .profiles("local")
                        .run(
                                // 명령행 인자: application-local.properties 의 server.address=127.0.0.1 보다 우선한다(properties() 는 기본값이라 진다).
                                "--spring.main.lazy-initialization=true",
                                "--server.address=0.0.0.0",
                                "--bantero.dev-user.id=00000000-0000-4000-8000-000000000001"))
                .rootCause()
                .hasMessageContaining("루프백");
    }

    @Test
    @DisplayName("환경변수 SERVER_ADDRESS(대문자·밑줄 표기)로 공개 주소를 줘도 가드가 잡는다 — getProperty 로 충분하다는 근거")
    void guardSeesRelaxedEnvironmentVariable() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.<String, Object>of("SERVER_ADDRESS", "0.0.0.0", "BANTERO_DEV_USER_ID", "00000000-0000-4000-8000-000000000001")));
        assertThatThrownBy(() -> new SpringApplicationBuilder(Config.class)
                        .web(WebApplicationType.NONE)
                        .environment(env)
                        .profiles("local")
                        .run())
                .rootCause()
                .hasMessageContaining("루프백");
    }
}
