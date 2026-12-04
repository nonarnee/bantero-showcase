package com.bantero.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hibernate.resource.jdbc.spi.StatementInspector;

/**
 * Hibernate 가 실제로 내보낸 SQL 을 기록한다(테스트 전용). {@code DatabaseTest} 가
 * {@code hibernate.session_factory.statement_inspector} 로 등록한다. JdbcClient 로 직접 실행한 SQL 은 기록되지 않는다.
 * 테스트는 병렬 실행하지 않으므로 정적 저장소를 쓴다.
 */
public class SqlRecorder implements StatementInspector {

    private static final List<String> STATEMENTS = new CopyOnWriteArrayList<>();

    @Override
    public String inspect(String sql) {
        STATEMENTS.add(sql);
        return sql;
    }

    public static void clear() {
        STATEMENTS.clear();
    }

    public static List<String> statements() {
        return List.copyOf(STATEMENTS);
    }

    /** 테스트 리포트(system-out)에 남겨 실제 실행된 SQL 을 보고할 수 있게 한다. */
    public static void print(String label) {
        System.out.println("SQL[" + label + "]:");
        STATEMENTS.forEach(s -> System.out.println("  " + s.replaceAll("\\s+", " ").trim()));
    }
}
