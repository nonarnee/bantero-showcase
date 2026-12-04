package com.bantero.seed;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.PostgresTestConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * 러너 연결 확인. {@code DatabaseTest} 는 매 테스트 전에 TRUNCATE 하므로 이 테스트는 상속하지 않고 부팅 직후 상태를 그대로 본다.
 * 컨테이너는 컨텍스트마다 새로 뜨므로(PostgresTestConfig) 시드 러너는 항상 빈 DB 에서 돈다.
 */
class SeedRunnerWiringTest {

    @SpringBootTest(properties = "bantero.seed.on-startup=true")
    @Import(PostgresTestConfig.class)
    @ActiveProfiles("local")
    static class OnStartup {
        @Autowired JdbcClient jdbc;

        @Test
        @DisplayName("local 프로파일이면 ApplicationRunner 가 부팅 때 시드를 넣는다(빈 DB 에서 actors 5·posts 1·comments 21)")
        void runnerSeedsAtStartup() {
            assertThat(jdbc.sql("select count(*) from actors").query(Long.class).single()).isEqualTo(5);
            assertThat(jdbc.sql("select count(*) from posts").query(Long.class).single()).isEqualTo(1);
            assertThat(jdbc.sql("select count(*) from comments").query(Long.class).single()).isEqualTo(21);
        }
    }

    @SpringBootTest(properties = "bantero.seed.on-startup=false")
    @Import(PostgresTestConfig.class)
    @ActiveProfiles("local")
    static class Disabled {
        @Autowired JdbcClient jdbc;

        @Test
        @DisplayName("bantero.seed.on-startup=false 면 러너가 시드를 넣지 않는다(LocalSeeder 빈은 남는다)")
        void runnerCanBeDisabled() {
            assertThat(jdbc.sql("select count(*) from comments").query(Long.class).single()).isZero();
        }
    }

    @Test
    @DisplayName("local 프로파일이 아니면 시드 러너와 LocalSeeder 빈이 만들어지지 않는다(운영 DB 에 시드가 들어갈 경로 없음)")
    void noSeedBeansOutsideLocal() {
        new ApplicationContextRunner()
                .withUserConfiguration(LocalSeeder.class, LocalSeedRunner.class)
                .withPropertyValues("spring.profiles.active=prod")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(LocalSeeder.class).doesNotHaveBean(LocalSeedRunner.class));
        new ApplicationContextRunner()
                .withUserConfiguration(LocalSeeder.class, LocalSeedRunner.class)
                .run(ctx -> assertThat(ctx).doesNotHaveBean(LocalSeeder.class).doesNotHaveBean(LocalSeedRunner.class));
    }
}
