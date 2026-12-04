package com.bantero.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/**
 * 인터리빙 실험용 수동 트랜잭션 세션(autocommit 끔). 실행한 SQL 의 행 수와 SQLState 를 {@link Outcome} 으로 돌려주고 {@link Observations} 에 기록한다.
 * 서비스·운영 코드를 거치지 않고 계약의 SQL 문장을 그대로 실행하는 독립 실험 도구다.
 */
public final class RawSession implements AutoCloseable {

    /** 실행 결과. rows 는 영향 행 수, sqlState 는 예외가 났을 때만 값이 있다. */
    public record Outcome(int rows, String sqlState, String message) {
        public boolean failed() {
            return sqlState != null;
        }
    }

    private final String name;
    private final Connection connection;
    private final Observations log;

    public RawSession(String name, DataSource ds, Observations log) throws SQLException {
        this(name, ds.getConnection(), log);
    }

    /** 앱 커넥션 풀(기본 10)과 무관하게 직접 연결한다. 40세션 동시 시험처럼 풀보다 많은 연결이 필요할 때 쓴다. */
    public static RawSession direct(String name, String url, String user, String password, Observations log) throws SQLException {
        RawSession session = new RawSession(name, DriverManager.getConnection(url, user, password), log);
        // 실수로 대기가 영원히 이어져 시험이 멈추는 일을 막는다. 락 대기가 10초를 넘으면 55P03 으로 실패해 결과에 드러난다.
        try (var st = session.connection.createStatement()) {
            st.execute("set lock_timeout = '10s'");
        }
        session.connection.commit();
        return session;
    }

    private RawSession(String name, Connection connection, Observations log) throws SQLException {
        this.name = name;
        this.log = log;
        this.connection = connection;
        this.connection.setAutoCommit(false);
    }

    /** select 결과(행 목록). 예외가 나면 rows 는 비고 sqlState 에 값이 있다. */
    public record Selected(List<List<Object>> rows, String sqlState) {}

    public Selected select(String label, String sql, Object... params) {
        List<List<Object>> rows = new ArrayList<>();
        String sqlState = null;
        try (PreparedStatement st = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                st.setObject(i + 1, params[i]);
            }
            try (var rs = st.executeQuery()) {
                int cols = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    List<Object> row = new ArrayList<>();
                    for (int c = 1; c <= cols; c++) {
                        row.add(rs.getObject(c));
                    }
                    rows.add(row);
                }
            }
        } catch (SQLException e) {
            sqlState = e.getSQLState();
        }
        log.note("%s 조회 [%s] 행=%s sqlState=%s".formatted(name, label, sqlState == null ? rows.size() : "-", sqlState));
        return new Selected(rows, sqlState);
    }

    /** 예외를 던지지 않고 결과로 돌려준다. 예외가 나면 이 트랜잭션은 중단 상태가 된다(PostgreSQL). */
    public Outcome update(String label, String sql, Object... params) {
        Outcome outcome;
        try (PreparedStatement st = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                st.setObject(i + 1, params[i]);
            }
            outcome = new Outcome(st.executeUpdate(), null, null);
        } catch (SQLException e) {
            outcome = new Outcome(-1, e.getSQLState(), e.getMessage());
        }
        log.note("%s 실행 [%s] 행=%s sqlState=%s".formatted(name, label, outcome.failed() ? "-" : outcome.rows(), outcome.sqlState()));
        return outcome;
    }

    public void commit() throws SQLException {
        connection.commit();
        log.note(name + " COMMIT");
    }

    public void rollback() throws SQLException {
        connection.rollback();
        log.note(name + " ROLLBACK");
    }

    @Override
    public void close() throws SQLException {
        try {
            if (!connection.isClosed() && !connection.getAutoCommit()) {
                connection.rollback();
            }
        } finally {
            connection.close();
        }
    }
}
