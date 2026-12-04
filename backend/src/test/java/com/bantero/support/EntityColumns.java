package com.bantero.support;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Transient;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * 엔티티 클래스가 매핑하는 컬럼 이름 집합을 리플렉션으로 구한다(@Column / @JoinColumn / 기본 이름 규칙 / @EmbeddedId 구성요소).
 * Hibernate 의 ddl-auto=validate 는 "엔티티가 매핑한 컬럼이 DB 에 있는가"만 검사하고, DB 에 있는데 엔티티가 매핑하지 않은 컬럼은 놓친다.
 * 이 집합을 information_schema 와 비교해 그 빈틈을 닫는다.
 */
public final class EntityColumns {

    private EntityColumns() {}

    public static Set<String> of(Class<?> entity) {
        Set<String> columns = new TreeSet<>();
        for (Class<?> c = entity; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                // JPA 는 static·transient 키워드·@Transient 필드를 영속 대상으로 보지 않는다.
                if (Modifier.isStatic(f.getModifiers()) || Modifier.isTransient(f.getModifiers()) || f.isAnnotationPresent(Transient.class)) {
                    continue;
                }
                if (f.isAnnotationPresent(EmbeddedId.class)) {
                    // 레코드 컴포넌트의 @Column 은 RecordComponent 가 아니라 같은 이름의 필드·접근자로 전파되므로 필드에서 읽는다.
                    for (Field component : f.getType().getDeclaredFields()) {
                        if (!Modifier.isStatic(component.getModifiers())) {
                            columns.add(component.getAnnotation(Column.class).name());
                        }
                    }
                } else if (f.isAnnotationPresent(JoinColumn.class)) {
                    columns.add(f.getAnnotation(JoinColumn.class).name());
                } else if (f.isAnnotationPresent(Column.class) && !f.getAnnotation(Column.class).name().isEmpty()) {
                    columns.add(f.getAnnotation(Column.class).name());
                } else {
                    columns.add(snakeCase(f.getName()));
                }
            }
        }
        return columns;
    }

    private static String snakeCase(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}
