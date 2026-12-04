package com.bantero.support;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 실제 Tomcat 을 임의 포트로 띄우는 스모크 테스트의 기반. MockMvc 가 건너뛰는 서블릿 컨테이너(경로 파싱, 필터 순서, /error)를 지난다.
 * 서버 스레드와 테스트 스레드가 다른 커밋을 보므로 {@code @Transactional} 격리는 쓸 수 없고, DatabaseTest 처럼 매 테스트 전에 TRUNCATE 한다.
 * 부팅 시드 러너는 끈다(필요한 테스트가 LocalSeeder.seed() 를 직접 부른다).
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bantero.seed.on-startup=false",
        // local 이 아닌 프로파일의 부팅 가드(NonLocalBootGuard, 계약 §7 개정 R6)가 요구하는 공개 URL. 시험용 값이며 local 시험에는 영향이 없다.
                TestPublicUrl.PROPERTY})
@Import(PostgresTestConfig.class)
public abstract class HttpSmokeTest {

    @LocalServerPort protected int port;
    @Autowired protected JdbcClient jdbc;

    protected RawHttp http;

    @BeforeEach
    void resetDatabaseAndClient() {
        jdbc.sql("truncate table accounts, ai_reply_jobs, ai_daily_budgets, idempotency_requests, comments, posts, actors").update();
        http = new RawHttp(port);
    }

    protected long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }
}
