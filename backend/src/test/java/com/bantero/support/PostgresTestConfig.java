package com.bantero.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 통합 테스트용 실제 PostgreSQL. 이미지는 IMPLEMENTATION-v01.md §2.1 의 고정 버전이며 latest 를 쓰지 않는다.
 * 컨테이너는 Spring 컨텍스트(캐시됨)당 하나이고 재사용(withReuse)하지 않는다 — 빈 DB 에서의 마이그레이션 검증을 가리지 않기 위해서다.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestConfig {

    public static final String IMAGE = "postgres:17.12";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(IMAGE);
    }
}
