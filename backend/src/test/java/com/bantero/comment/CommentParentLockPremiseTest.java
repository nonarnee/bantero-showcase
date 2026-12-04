package com.bantero.comment;

import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bantero.support.DatabaseTest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * RT-23: 부모 {@code FOR SHARE} 가 왜 필요한지 보이는 음성 대조와, 그 잠금이 실제로 삭제를 직렬화하는지 지키는 시험(ADR 0005, 계약 §3.4).
 * 답글 INSERT 의 FK 검사는 부모에 KEY SHARE 만 잡고, 삭제 UPDATE(FOR NO KEY UPDATE)는 이와 충돌하지 않는다. 그래서 잠금 없이는
 * "삭제된 부모 아래 ACTIVE 답글"이 생긴다. {@code lockParent} 의 {@code FOR SHARE} 를 지우면 두 번째 시험이 실패해야 한다.
 */
class CommentParentLockPremiseTest extends DatabaseTest {

    @Autowired DataSource dataSource;
    @Autowired CommentRepository comments;

    private UUID parent;

    @BeforeEach
    void seed() {
        db.baseline();
        parent = db.rootComment(POST_1);
    }

    private String status(UUID id) {
        return jdbc.sql("select status from comments where id = :id").param("id", id).query(String.class).single();
    }

    @Test
    @DisplayName("음성 대조: 부모 잠금 없이 답글을 넣으면 삭제가 대기하지 않고 통과해, 삭제된 부모 아래 ACTIVE 답글이 남는다")
    void withoutParentLockRaceHappens() throws Exception {
        UUID reply = UUID.randomUUID();
        try (Connection insertConn = dataSource.getConnection(); Connection deleteConn = dataSource.getConnection()) {
            insertConn.setAutoCommit(false);
            deleteConn.setAutoCommit(false);
            try (var st = insertConn.prepareStatement("""
                    insert into comments (id, post_id, author_id, root_comment_id, reply_to_comment_id, body, status, created_at)
                    values (?, ?, ?, ?, ?, 'r', 'ACTIVE', clock_timestamp() + interval '1 second')
                    """)) {
                st.setObject(1, reply);
                st.setObject(2, POST_1);
                st.setObject(3, HUMAN);
                st.setObject(4, parent);
                st.setObject(5, parent);
                st.executeUpdate();
            }
            // 삭제는 잠금 대기 없이 끝나야 한다(대기하면 500ms 뒤 lock_timeout 으로 실패해 이 시험이 깨진다).
            try (var st = deleteConn.createStatement()) {
                st.execute("set local lock_timeout = '500ms'");
            }
            try (var st = deleteConn.prepareStatement("update comments set status = 'DELETED', body = null, deleted_at = clock_timestamp() where id = ?")) {
                st.setObject(1, parent);
                assertThat(st.executeUpdate()).isEqualTo(1);
            }
            deleteConn.commit();
            insertConn.commit();
        }
        assertThat(status(parent)).isEqualTo("DELETED");
        assertThat(status(reply)).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("lockParent 의 FOR SHARE 는 삭제 UPDATE 를 대기시키고(lock_timeout 으로 실패), 잠금을 풀면 삭제가 통과한다")
    void lockParentBlocksDelete() {
        TransactionTemplate holder = new TransactionTemplate(transactionManager);
        TransactionTemplate deleter = new TransactionTemplate(transactionManager);
        deleter.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); // 별도 연결에서 삭제한다
        holder.executeWithoutResult(h -> {
            assertThat(comments.lockParent(parent, POST_1)).isPresent();
            assertThatThrownBy(() -> deleter.executeWithoutResult(d -> {
                jdbc.sql("set local lock_timeout = '500ms'").update();
                comments.softDelete(parent, HUMAN);
            })).isInstanceOf(DataAccessException.class)
                    .rootCause().isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("55P03"));
        });
        assertThat(status(parent)).isEqualTo("ACTIVE");
        deleter.executeWithoutResult(d -> assertThat(comments.softDelete(parent, HUMAN)).isEqualTo(1));
        assertThat(status(parent)).isEqualTo("DELETED");
    }
}
