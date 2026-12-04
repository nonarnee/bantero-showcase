package com.bantero.stage3;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.PostgresTestConfig;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * T6-7 (V1 데이터가 있는 DB 경로, 계약 stage3-api-db.md §2.1). Spring 없이 Flyway 를 직접 써서 V1 까지만 적용하고 행을 넣은 뒤,
 * 운영 V2 를 그 위에 적용한다. V1 파일은 바뀌지 않는다.
 * 이 시험은 마이그레이션이 성공하고 기존 행이 그대로인지만 확인한다(Hibernate validate 는 스키마 컨텍스트가 뜨는 것으로 {@link D4SchemaCandidateTest} 가 확인).
 */
class D4UpgradeFromV1Test {

    @Test
    @DisplayName("T6-7: V1 데이터(원댓글·답글·삭제 댓글·멱등 키 행)가 있는 DB 위에 V2 가 성공하고 기존 행은 그대로이며 새 컬럼은 모두 NULL 이다")
    void candidateAppliesOverV1Data() throws SQLException {
        try (PostgreSQLContainer pg = new PostgreSQLContainer(PostgresTestConfig.IMAGE)) {
            pg.start();
            Flyway v1Only = Flyway.configure().dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                    .locations("classpath:db/migration").target("1").load();
            assertThat(v1Only.migrate().success).isTrue();

            try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
                st.execute("insert into actors(id, kind, display_name) values ('00000000-0000-0000-0000-0000000000a1', 'HUMAN', '사람'), ('00000000-0000-0000-0000-0000000000a2', 'AI', '나사')");
                st.execute("insert into posts(id, author_id, title, category, body, created_at) values ('00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000a1', 't', 'c', 'b', now())");
                st.execute("""
                        insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at, deleted_at) values
                        ('00000000-0000-0000-0000-0000000000c1', '00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000a2', null, null, '나사 댓글', 'ACTIVE', now(), null),
                        ('00000000-0000-0000-0000-0000000000c2', '00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000a1', '00000000-0000-0000-0000-0000000000c1', '00000000-0000-0000-0000-0000000000c1', '답글', 'ACTIVE', now(), null),
                        ('00000000-0000-0000-0000-0000000000c3', '00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000a1', null, null, null, 'DELETED', now(), now())
                        """);
                st.execute("insert into idempotency_requests(actor_id, key, request_hash, comment_id) values ('00000000-0000-0000-0000-0000000000a1', '00000000-0000-0000-0000-0000000000d1', decode(repeat('ab', 32), 'hex'), '00000000-0000-0000-0000-0000000000c2')");
            }

            // V2 까지로 고정한다(이 시험의 의미는 "V1 데이터 위에 V2 하나 적용"). V2 → V3 업그레이드는 V3UpgradeFromV2Test 가 본다.
            Flyway withV2 = Flyway.configure().dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                    .locations("classpath:db/migration").target("2").load();
            MigrateResult result = withV2.migrate();
            assertThat(result.success).as("V2 적용").isTrue();
            assertThat(result.migrationsExecuted).as("새로 적용된 마이그레이션 수(V2 하나)").isEqualTo(1);

            try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
                assertThat(count(st, "select count(*) from comments")).isEqualTo(3);
                assertThat(count(st, "select count(*) from comments where status = 'ACTIVE' and body is not null")).isEqualTo(2);
                assertThat(count(st, "select count(*) from comments where status = 'DELETED' and body is null and deleted_at is not null")).isEqualTo(1);
                assertThat(count(st, "select count(*) from idempotency_requests")).isEqualTo(1);
                assertThat(count(st, "select count(*) from comments where generated_by_job_id is not null")).as("기존 행의 새 컬럼은 NULL").isZero();
                List<String> tables = List.of("ai_reply_jobs", "ai_daily_budgets");
                for (String table : tables) {
                    assertThat(count(st, "select count(*) from information_schema.tables where table_name = '" + table + "'")).as(table).isEqualTo(1);
                }
                var rs = st.executeQuery("select string_agg(version || ':' || success, ',' order by installed_rank) from flyway_schema_history where version is not null");
                rs.next();
                assertThat(rs.getString(1)).isEqualTo("1:true,2:true");
            }
        }
    }

    private static long count(java.sql.Statement st, String sql) throws SQLException {
        try (var rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
