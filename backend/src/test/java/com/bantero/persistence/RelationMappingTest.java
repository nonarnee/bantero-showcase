package com.bantero.persistence;

import static com.bantero.support.ConstraintAssertions.CHECK_VIOLATION;
import static com.bantero.support.ConstraintAssertions.FOREIGN_KEY_VIOLATION;
import static com.bantero.support.ConstraintAssertions.assertViolation;
import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.POST_2;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.actor.ActorRepository;
import com.bantero.comment.Comment;
import com.bantero.comment.CommentRepository;
import com.bantero.comment.CommentStatus;
import com.bantero.support.DatabaseTest;
import com.bantero.support.SqlRecorder;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.hibernate.proxy.HibernateProxy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * RT-31: 복합 FK·자기 참조 컬럼의 JPA 매핑(스칼라 UUID + 같은 컬럼의 읽기 전용 연관)이 저장·조회되고,
 * Hibernate 경로로 저장해도 Flyway 가 만든 DB 제약이 그대로 적용된다.
 */
class RelationMappingTest extends DatabaseTest {

    private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    @Autowired ActorRepository actors;
    @Autowired CommentRepository comments;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        db.baseline();
        tx = new TransactionTemplate(transactionManager);
        SqlRecorder.clear();
    }

    private Comment newRoot(UUID postId, String body) {
        return new Comment(UUID.randomUUID(), postId, actors.getReferenceById(HUMAN), null, null, body, CommentStatus.ACTIVE, T, null, null);
    }

    private Comment newReply(UUID postId, UUID rootId, UUID parentId, String body, Instant at) {
        return new Comment(UUID.randomUUID(), postId, actors.getReferenceById(AI), rootId, parentId, body, CommentStatus.ACTIVE, at, null, null);
    }

    @Test
    @DisplayName("RT-31: 원댓글과 답글을 저장하고 읽으면 스칼라 UUID 와 읽기 전용 연관이 모두 올바르다 (getter 로 읽는다)")
    void rootAndReplyRoundTrip() {
        Comment root = newRoot(POST_1, "원댓글");
        Comment reply = newReply(POST_1, root.getId(), root.getId(), "답글", T.plusSeconds(1));
        tx.executeWithoutResult(s -> { comments.save(root); comments.save(reply); });

        tx.executeWithoutResult(s -> {
            Comment loadedReply = comments.findById(reply.getId()).orElseThrow();
            assertThat(loadedReply.getRootCommentId()).isEqualTo(root.getId());
            assertThat(loadedReply.getReplyToCommentId()).isEqualTo(root.getId());
            assertThat(loadedReply.getReplyTo()).isInstanceOf(HibernateProxy.class);        // 지연 로딩 프록시
            assertThat(loadedReply.getReplyTo().getBody()).isEqualTo("원댓글");               // getter 접근은 초기화한다
            assertThat(loadedReply.getRoot().getId()).isEqualTo(root.getId());

            Comment loadedRoot = comments.findById(root.getId()).orElseThrow();
            assertThat(loadedRoot.getRootCommentId()).isNull();
            assertThat(loadedRoot.getReplyToCommentId()).isNull();
            assertThat(loadedRoot.getReplyTo()).isNull();                                   // 원댓글: 두 컬럼 NULL 이 그대로 매핑됨
            assertThat(loadedRoot.getRoot()).isNull();
        });
    }

    @Test
    @DisplayName("RT-31: 읽기 전용 연관을 겹쳐 매핑해도 INSERT 는 reply_to_comment_id·root_comment_id 를 각각 한 번만 쓴다")
    void insertWritesRelationColumnsOnce() {
        Comment root = newRoot(POST_1, "원댓글");
        tx.executeWithoutResult(s -> comments.save(root));
        SqlRecorder.clear();
        Comment reply = newReply(POST_1, root.getId(), root.getId(), "답글", T.plusSeconds(1));
        tx.executeWithoutResult(s -> comments.save(reply));
        SqlRecorder.print("insert reply");
        List<String> inserts = SqlRecorder.statements().stream().filter(q -> q.startsWith("insert into comments")).toList();
        assertThat(inserts).hasSize(1);
        assertThat(inserts.get(0).split("reply_to_comment_id", -1).length - 1).isEqualTo(1);
        assertThat(inserts.get(0).split("root_comment_id", -1).length - 1).isEqualTo(1);
        assertThat(SqlRecorder.statements()).noneMatch(q -> q.startsWith("select"));
    }

    @Test
    @DisplayName("RT-31: 다른 게시글의 댓글을 부모로 지정한 답글을 Hibernate 로 저장해도 fk_comments_thread 가 거절한다")
    void entityPathStillHitsCompositeForeignKey() {
        Comment rootInPost1 = newRoot(POST_1, "post1 원댓글");
        Comment rootInPost2 = newRoot(POST_2, "post2 원댓글");
        tx.executeWithoutResult(s -> { comments.save(rootInPost1); comments.save(rootInPost2); });
        Comment crossPost = newReply(POST_2, rootInPost2.getId(), rootInPost1.getId(), "교차", T.plusSeconds(1));
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread", () -> tx.executeWithoutResult(s -> comments.save(crossPost)));
        assertThat(jdbc.sql("select count(*) from comments where body = '교차'").query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("RT-07: 루트로 지정한 댓글이 답글인 행을 Hibernate 로 저장해도 fk_comments_thread 가 거절한다")
    void entityPathRejectsRootThatIsAReply() {
        Comment root = newRoot(POST_1, "원댓글");
        tx.executeWithoutResult(s -> comments.save(root));
        Comment reply = newReply(POST_1, root.getId(), root.getId(), "답글", T.plusSeconds(1));
        tx.executeWithoutResult(s -> comments.save(reply));
        Comment bad = newReply(POST_1, reply.getId(), reply.getId(), "루트가 답글", T.plusSeconds(2));
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread", () -> tx.executeWithoutResult(s -> comments.save(bad)));
        assertThat(jdbc.sql("select count(*) from comments where body = '루트가 답글'").query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("RT-31: 한쪽만 NULL 인 부모 컬럼도 Hibernate 경로에서 ck_comments_root_reply_both_or_neither 가 거절한다")
    void entityPathStillHitsCheckConstraint() {
        Comment root = newRoot(POST_1, "원댓글");
        tx.executeWithoutResult(s -> comments.save(root));
        Comment halfNull = newReply(POST_1, null, root.getId(), "반쪽", T.plusSeconds(1));
        assertViolation(CHECK_VIOLATION, "ck_comments_root_reply_both_or_neither", () -> tx.executeWithoutResult(s -> comments.save(halfNull)));
    }

    @Test
    @DisplayName("RT-31 (정적 점검): 겹친 연관은 insertable/updatable=false 이고 엔티티에 setter 가 없다 — 동작 보장은 읽기 전용 해제 시 기동에 실패하는 변이(README E4)에 있다")
    void overlappingAssociationsAreDeclaredReadOnly() {
        // 어노테이션 값과 setter 부재만 리플렉션으로 고정한다. 실제 쓰기 동작은 이 테스트가 검증하지 않는다.
        var fields = java.util.Arrays.stream(Comment.class.getDeclaredFields())
                .filter(f -> f.getName().equals("root") || f.getName().equals("replyTo")).toList();
        assertThat(fields).hasSize(2).allSatisfy(f -> {
            var jc = f.getAnnotation(jakarta.persistence.JoinColumn.class);
            assertThat(jc.insertable()).isFalse();
            assertThat(jc.updatable()).isFalse();
        });
        assertThat(java.util.Arrays.stream(Comment.class.getMethods()).filter(m -> m.getName().startsWith("set"))).isEmpty();
    }
}
