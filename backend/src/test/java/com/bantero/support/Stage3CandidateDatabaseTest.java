package com.bantero.support;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 3단계 스키마(운영 마이그레이션 V1 + V2)를 올린 실제 PostgreSQL 통합 테스트의 기반. PR ① 이전에는 테스트 리소스의 후보 V2 를 썼으나 이제 운영 마이그레이션을 그대로 쓴다.
 * 부팅 시 {@code ddl-auto=validate} 가 통과하는 것도 이 컨텍스트가 뜨는 것으로 확인된다.
 * comments 와 ai_reply_jobs 는 서로를 참조하므로 TRUNCATE 는 반드시 같은 문장에 넣는다.
 */
@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.bantero.support.SqlRecorder",
        "bantero.seed.on-startup=false",
        // local 이 아닌 프로파일의 부팅 가드(NonLocalBootGuard, 계약 §7 개정 R6)가 요구하는 공개 URL. 시험용 값이며 local 시험에는 영향이 없다.
        TestPublicUrl.PROPERTY})
@org.springframework.context.annotation.Import(PostgresTestConfig.class)
public abstract class Stage3CandidateDatabaseTest {

    @Autowired protected JdbcClient jdbc;
    @Autowired protected PlatformTransactionManager transactionManager;

    protected DbFixtures db;

    @BeforeEach
    void resetDatabase() {
        jdbc.sql("truncate table accounts, ai_reply_jobs, ai_daily_budgets, idempotency_requests, comments, posts, actors").update();
        db = new DbFixtures(jdbc);
    }
}
