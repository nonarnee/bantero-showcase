package com.bantero.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.PostgresTestConfig;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** V2 까지 적용되고 행이 있는 DB 위에 V3 가 성공하고 기존 행은 그대로다(운영 DB 는 아직 없지만 개발 DB 경로). */
class V3UpgradeFromV2Test {

    @Test
    @DisplayName("V2 데이터(사람·AI actor, 게시글) 위에 V3 하나가 적용되고 기존 행·actors 제약은 그대로이며 accounts 는 비어 있다")
    void v3AppliesOverV2Data() throws Exception {
        try (PostgreSQLContainer pg = new PostgreSQLContainer(PostgresTestConfig.IMAGE)) {
            pg.start();
            Flyway v2 = Flyway.configure().dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                    .locations("classpath:db/migration").target("2").load();
            assertThat(v2.migrate().success).isTrue();
            try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
                st.execute("insert into actors(id, kind, display_name, seed_key) values ('00000000-0000-0000-0000-0000000000a1', 'HUMAN', '사람', 'h'), ('00000000-0000-0000-0000-0000000000a2', 'AI', '나사', 'ai')");
                st.execute("insert into posts(id, author_id, title, category, body, created_at) values ('00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000a1', 't', 'c', 'b', now())");
            }

            MigrateResult result = Flyway.configure().dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                    .locations("classpath:db/migration").load().migrate();
            assertThat(result.success).isTrue();
            assertThat(result.migrationsExecuted).as("V3 하나").isEqualTo(1);

            try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
                assertThat(scalar(st.executeQuery("select count(*) from actors"))).isEqualTo("2");
                assertThat(scalar(st.executeQuery("select count(*) from posts"))).isEqualTo("1");
                assertThat(scalar(st.executeQuery("select count(*) from accounts"))).isEqualTo("0");
                assertThat(scalar(st.executeQuery("select string_agg(version || ':' || success, ',' order by installed_rank) from flyway_schema_history where version is not null")))
                        .isEqualTo("1:true,2:true,3:true");
            }
        }
    }

    private static String scalar(ResultSet rs) throws Exception {
        try (rs) {
            rs.next();
            return rs.getString(1);
        }
    }
}
