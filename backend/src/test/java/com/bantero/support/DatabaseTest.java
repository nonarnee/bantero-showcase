package com.bantero.support;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 실제 PostgreSQL 을 쓰는 통합 테스트의 공통 기반.
 * 테스트마다 {@code @Transactional} 롤백을 쓰지 않는다: 지연 FK 는 커밋 시점에 검사되고, 제약 위반 시 트랜잭션이 중단 상태가 되며,
 * 동시성 테스트는 커밋된 데이터가 필요하기 때문이다. 대신 매 테스트 전에 TRUNCATE 한다.
 */
@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.bantero.support.SqlRecorder",
        // 부팅 때 도는 local 시드 러너는 끈다: 테스트는 매 테스트 전 TRUNCATE 하고, 러너 버그가 모든 local 통합 테스트를 깨뜨리는 결합을 피한다.
        // 시드가 필요한 테스트는 LocalSeeder.seed() 를 직접 부르고, 러너 연결은 SeedRunnerWiringTest 가 켜서 확인한다.
        "bantero.seed.on-startup=false",
        // local 프로파일의 AI 설정(stub + worker)이 AI 와 무관한 기존 시험에 작업을 만들거나 백그라운드 폴링을 켜지 않도록 기본은 off 로 둔다.
        // AI 시험(AiApiTestBase)은 @TestPropertySource 로 덮어쓴다.
        "bantero.ai.mode=off", "bantero.ai.worker.auto-poll=false",
        // local 이 아닌 프로파일의 부팅 가드(NonLocalBootGuard, 계약 §7 개정 R6)가 요구하는 공개 URL. 시험용 값이며 local 시험에는 영향이 없다.
        TestPublicUrl.PROPERTY})
@org.springframework.context.annotation.Import(PostgresTestConfig.class)
public abstract class DatabaseTest {

    @Autowired protected JdbcClient jdbc;
    @Autowired protected PlatformTransactionManager transactionManager;

    protected DbFixtures db;

    @BeforeEach
    void resetDatabase() {
        jdbc.sql("truncate table accounts, ai_reply_jobs, ai_daily_budgets, idempotency_requests, comments, posts, actors").update();
        db = new DbFixtures(jdbc);
    }
}
