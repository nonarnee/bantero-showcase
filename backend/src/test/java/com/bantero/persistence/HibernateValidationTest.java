package com.bantero.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.actor.Actor;
import com.bantero.auth.Account;
import com.bantero.comment.Comment;
import com.bantero.idempotency.IdempotencyRequest;
import com.bantero.post.Post;
import com.bantero.support.DatabaseTest;
import com.bantero.support.EntityColumns;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Table;
import jakarta.persistence.metamodel.EntityType;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;

/**
 * RT-01 완성: Hibernate ddl-auto=validate 가 켜진 채 정식 엔티티 4개로 컨텍스트가 뜬다(이 테스트가 실행된다는 사실 자체가 validate 통과다).
 * validate 는 "엔티티가 매핑한 컬럼이 DB 에 있고 타입이 호환되는가"만 보므로, 반대 방향(DB 컬럼을 엔티티가 모두 매핑하는가)은 따로 검증한다.
 */
class HibernateValidationTest extends DatabaseTest {

    @Autowired Environment environment;
    @Autowired EntityManager em;

    @Test
    @DisplayName("RT-01: ddl-auto=validate 설정으로 컨텍스트가 기동했고, 스키마를 만드는 설정(create/update)이 아니다")
    void ddlAutoIsValidate() {
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
    }

    @Test
    @DisplayName("RT-01: 관리되는 엔티티는 정확히 5개(2단계 4개 + B0-β 계정)이고 계약의 테이블에 매핑된다")
    void exactlyTheFourStage2Entities() {
        Set<Class<?>> managed = em.getMetamodel().getEntities().stream().map(EntityType::getJavaType).collect(Collectors.toSet());
        assertThat(managed).containsExactlyInAnyOrder(Actor.class, Post.class, Comment.class, IdempotencyRequest.class, Account.class);
        List<String> tables = managed.stream().map(c -> c.getAnnotation(Table.class).name()).sorted().toList();
        assertThat(tables).containsExactly("accounts", "actors", "comments", "idempotency_requests", "posts");
        managed.forEach(c -> assertThat(c.isAnnotationPresent(Entity.class)).isTrue());
    }

    @Test
    @DisplayName("RT-01: 엔티티가 매핑하는 컬럼 집합이 DB 테이블의 컬럼 집합과 정확히 같다 (validate 가 놓치는 방향)")
    void entityColumnsEqualTableColumns() {
        for (Class<?> entity : List.of(Actor.class, Post.class, Comment.class, IdempotencyRequest.class, Account.class)) {
            String table = entity.getAnnotation(Table.class).name();
            Set<String> dbColumns = new TreeSet<>(jdbc.sql("select column_name from information_schema.columns where table_schema = 'public' and table_name = :t")
                    .param("t", table).query(String.class).list());
            // thread_root 는 DB 생성 컬럼(RT-07)이라 의도적으로 매핑하지 않는다. 이 예외 하나만 허용한다.
            if (entity == Comment.class) {
                dbColumns.remove("thread_root");
            }
            assertThat(EntityColumns.of(entity)).as("엔티티 %s 의 매핑 컬럼 vs 테이블 %s", entity.getSimpleName(), table).isEqualTo(dbColumns);
        }
    }
}
