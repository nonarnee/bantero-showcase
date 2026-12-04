package com.bantero.support;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 운영 코드를 고치지 않고 운영 트랜잭션을 "행 락을 쥔 채" 원하는 지점에서 멈추는 시험 전용 정지점.
 * 예산·작업 행을 UPDATE 하는 문장 직후(커밋 전)에 AFTER ROW 트리거가 키별 advisory 공유 락을 요청한다. 시험이 같은 키의 배타 락을 쥐고 있는 동안에만
 * 그 트랜잭션이 멈추고(행 락은 유지), 쥐고 있지 않으면 즉시 지나간다. 락 대기는 pg_stat_activity 에서 {@code wait_event_type = 'Lock'} 으로 보인다.
 * 트리거와 함수는 시험이 설치하고 {@link #uninstall} 로 지운다(운영 스키마·마이그레이션과 무관).
 */
public final class PausePoints {

    private PausePoints() {}

    public static String budgetKey(Object date) {
        return "budget:" + date;
    }

    public static String jobKey(Object jobId) {
        return "job:" + jobId;
    }

    public static void install(JdbcClient jdbc) {
        jdbc.sql("""
                create or replace function test_pause_budget() returns trigger language plpgsql as $$
                begin perform pg_advisory_xact_lock_shared(hashtext('budget:' || NEW.budget_date_utc::text)); return NEW; end $$
                """).update();
        jdbc.sql("create or replace function test_pause_job() returns trigger language plpgsql as $$ begin perform pg_advisory_xact_lock_shared(hashtext('job:' || NEW.id::text)); return NEW; end $$").update();
        jdbc.sql("drop trigger if exists test_pause_budget on ai_daily_budgets").update();
        jdbc.sql("drop trigger if exists test_pause_job on ai_reply_jobs").update();
        jdbc.sql("create trigger test_pause_budget after insert or update on ai_daily_budgets for each row execute function test_pause_budget()").update();
        jdbc.sql("create trigger test_pause_job after update on ai_reply_jobs for each row execute function test_pause_job()").update();
    }

    public static void uninstall(JdbcClient jdbc) {
        jdbc.sql("drop trigger if exists test_pause_budget on ai_daily_budgets").update();
        jdbc.sql("drop trigger if exists test_pause_job on ai_reply_jobs").update();
        jdbc.sql("drop function if exists test_pause_budget()").update();
        jdbc.sql("drop function if exists test_pause_job()").update();
    }

    /** 키의 배타 advisory 락을 별도 연결에서 쥔다. close() 가 풀어 주고 연결을 돌려준다(시험이 실패해도 try-with-resources 로 풀린다). */
    public static Gate hold(DataSource ds, String key) throws SQLException {
        return new Gate(ds.getConnection(), key);
    }

    public static final class Gate implements AutoCloseable {
        private final Connection connection;
        private final String key;
        private boolean open = true;

        private Gate(Connection connection, String key) throws SQLException {
            this.connection = connection;
            this.key = key;
            try (var st = connection.prepareStatement("select pg_advisory_lock(hashtext(?))")) {
                st.setString(1, key);
                st.execute();
            }
        }

        /** 정지점을 연다: 멈춰 있던 트랜잭션이 이어서 진행한다. */
        public void open() throws SQLException {
            if (!open) {
                return;
            }
            open = false;
            try (var st = connection.prepareStatement("select pg_advisory_unlock(hashtext(?))")) {
                st.setString(1, key);
                st.execute();
            }
        }

        @Override
        public void close() throws SQLException {
            try {
                open();
            } finally {
                connection.close();
            }
        }
    }
}
