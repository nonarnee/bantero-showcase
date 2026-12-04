package com.bantero.support;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 테이블의 한 행을 컬럼 이름 → 값 맵으로 읽는다(엔티티를 거치지 않는다).
 * 엔티티가 두 컬럼을 맞바꿔 매핑하면 쓰기와 읽기가 같은 쪽으로 어긋나 엔티티 왕복으로는 상쇄되므로,
 * 매핑 검증은 엔티티로 저장한 뒤 이 헬퍼로 실제 컬럼 값을 대조해야 한다. timestamptz 는 Instant 로 정규화한다.
 */
public final class DbRows {

    private DbRows() {}

    public static Map<String, Object> single(JdbcClient jdbc, String table, String where, Map<String, ?> params) {
        return jdbc.sql("select * from " + table + " where " + where).params(params).query(DbRows::toMap).single();
    }

    private static Map<String, Object> toMap(ResultSet rs, int rowNum) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            Object value;
            if ("timestamptz".equals(meta.getColumnTypeName(i))) {
                OffsetDateTime odt = rs.getObject(i, OffsetDateTime.class);
                value = odt == null ? null : odt.toInstant();
            } else {
                value = rs.getObject(i);
            }
            row.put(meta.getColumnLabel(i), value);
        }
        return row;
    }
}
