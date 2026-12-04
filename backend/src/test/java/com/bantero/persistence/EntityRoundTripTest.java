package com.bantero.persistence;

import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.bantero.actor.Actor;
import com.bantero.actor.ActorKind;
import com.bantero.actor.ActorRepository;
import com.bantero.comment.Comment;
import com.bantero.comment.CommentRepository;
import com.bantero.comment.CommentStatus;
import com.bantero.idempotency.IdempotencyRequest;
import com.bantero.idempotency.IdempotencyRequestId;
import com.bantero.idempotency.IdempotencyRequestRepository;
import com.bantero.post.Post;
import com.bantero.post.PostRepository;
import com.bantero.support.DatabaseTest;
import com.bantero.support.DbRows;
import com.bantero.support.SqlRecorder;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.PropertyValueException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 4개 엔티티의 매핑 정확성. 두 방향으로 확인한다.
 * (1) 엔티티로 저장하고 원시 SQL 로 **컬럼 값을 직접** 대조한다 — 같은 타입의 컬럼을 맞바꿔 매핑하면(쓰기·읽기가 같이 어긋나) 엔티티 왕복만으로는 잡히지 않기 때문이다.
 * (2) 원시 SQL 로 넣고 엔티티로 읽는다.
 * 각 컬럼에는 서로 다른 값을 넣어 교차 매핑이 드러나게 한다.
 */
class EntityRoundTripTest extends DatabaseTest {

    private static final Instant T = Instant.parse("2026-01-01T00:00:00.123456Z");

    @Autowired ActorRepository actors;
    @Autowired PostRepository posts;
    @Autowired CommentRepository comments;
    @Autowired IdempotencyRequestRepository idempotency;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
    }

    private static Map<String, Object> expected(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // ---- 엔티티 → 원시 컬럼 값 ----

    @Test
    @DisplayName("Actor: 엔티티로 저장하면 각 컬럼에 의도한 값이 들어간다")
    void actorColumnsHoldExpectedValues() {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> actors.save(new Actor(id, ActorKind.AI, "NAME-display", "https://avatar.example/a.png", "SEED-actor")));
        Map<String, Object> row = DbRows.single(jdbc, "actors", "id = :id", Map.of("id", id));
        assertThat(row).usingRecursiveComparison().isEqualTo(expected(
                "id", id, "kind", "AI", "display_name", "NAME-display", "avatar_url", "https://avatar.example/a.png", "seed_key", "SEED-actor"));
    }

    @Test
    @DisplayName("Post: 서로 다른 값을 넣은 모든 컬럼이 같은 이름의 컬럼에 저장된다 (title↔body, source_label↔source_summary 교차 매핑을 잡는다)")
    void postColumnsHoldExpectedValues() {
        db.actor(HUMAN, "HUMAN", "주말감자", null);
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> posts.save(new Post(id, actors.getReferenceById(HUMAN),
                "TITLE-1", "CATEGORY-1", "BODY-1", "LABEL-1", "SUMMARY-1", true, T, "SEED-post")));
        Map<String, Object> row = DbRows.single(jdbc, "posts", "id = :id", Map.of("id", id));
        assertThat(row).usingRecursiveComparison().isEqualTo(expected(
                "id", id, "author_id", HUMAN, "title", "TITLE-1", "category", "CATEGORY-1", "body", "BODY-1",
                "source_label", "LABEL-1", "source_summary", "SUMMARY-1", "is_sample", true, "created_at", T, "seed_key", "SEED-post"));
    }

    @Test
    @DisplayName("Comment: 답글의 모든 컬럼(post_id, author_id, root/reply_to, 본문, 상태, 시각, seed_key)이 의도한 컬럼에 저장된다")
    void commentColumnsHoldExpectedValues() {
        db.baseline();
        UUID root = UUID.randomUUID();
        UUID reply = UUID.randomUUID();
        UUID deleted = UUID.randomUUID();
        tx.executeWithoutResult(s -> {
            comments.save(new Comment(root, POST_1, actors.getReferenceById(HUMAN), null, null, "BODY-root", CommentStatus.ACTIVE, T, null, "SEED-root"));
            comments.save(new Comment(reply, POST_1, actors.getReferenceById(com.bantero.support.DbFixtures.AI), root, root, "BODY-reply 😀", CommentStatus.ACTIVE, T.plusSeconds(1), null, "SEED-reply"));
            comments.save(new Comment(deleted, POST_1, actors.getReferenceById(HUMAN), root, reply, null, CommentStatus.DELETED, T.plusSeconds(2), T.plusSeconds(60), "SEED-deleted"));
        });
        assertThat(DbRows.single(jdbc, "comments", "id = :id", Map.of("id", root))).usingRecursiveComparison().isEqualTo(expected(
                "id", root, "post_id", POST_1, "author_id", HUMAN, "root_comment_id", null, "reply_to_comment_id", null,
                "body", "BODY-root", "status", "ACTIVE", "created_at", T, "deleted_at", null, "seed_key", "SEED-root", "thread_root", root, "generated_by_job_id", null));
        assertThat(DbRows.single(jdbc, "comments", "id = :id", Map.of("id", reply))).usingRecursiveComparison().isEqualTo(expected(
                "id", reply, "post_id", POST_1, "author_id", com.bantero.support.DbFixtures.AI, "root_comment_id", root, "reply_to_comment_id", root,
                "body", "BODY-reply 😀", "status", "ACTIVE", "created_at", T.plusSeconds(1), "deleted_at", null, "seed_key", "SEED-reply", "thread_root", root, "generated_by_job_id", null));
        assertThat(DbRows.single(jdbc, "comments", "id = :id", Map.of("id", deleted))).usingRecursiveComparison().isEqualTo(expected(
                "id", deleted, "post_id", POST_1, "author_id", HUMAN, "root_comment_id", root, "reply_to_comment_id", reply,
                "body", null, "status", "DELETED", "created_at", T.plusSeconds(2), "deleted_at", T.plusSeconds(60), "seed_key", "SEED-deleted", "thread_root", root, "generated_by_job_id", null));
    }

    @Test
    @DisplayName("IdempotencyRequest: 복합 기본키·해시·댓글 ID·시각이 의도한 컬럼에 저장된다")
    void idempotencyColumnsHoldExpectedValues() {
        db.baseline();
        UUID commentId = db.rootComment(POST_1);
        UUID key = UUID.randomUUID();
        byte[] hash = new byte[32];
        for (int i = 0; i < hash.length; i++) {
            hash[i] = (byte) (i + 1);
        }
        tx.executeWithoutResult(s -> idempotency.save(new IdempotencyRequest(new IdempotencyRequestId(HUMAN, key), hash, commentId, T)));
        Map<String, Object> row = DbRows.single(jdbc, "idempotency_requests", "actor_id = :a and key = :k", Map.of("a", HUMAN, "k", key));
        assertThat(row).usingRecursiveComparison().isEqualTo(expected(
                "actor_id", HUMAN, "key", key, "request_hash", hash, "comment_id", commentId, "created_at", T));
    }

    // ---- 원시 컬럼 값 → 엔티티 ----

    @Test
    @DisplayName("원시 SQL 로 넣은 행을 엔티티로 읽으면 모든 필드가 의도한 컬럼의 값이다")
    void entitiesReadValuesFromExpectedColumns() {
        db.baseline();
        UUID postId = UUID.randomUUID();
        UUID rootId = UUID.randomUUID();
        UUID replyId = UUID.randomUUID();
        jdbc.sql("""
                insert into posts(id, author_id, title, category, body, source_label, source_summary, is_sample, created_at, seed_key)
                values (:id, :author, 'TITLE-2', 'CATEGORY-2', 'BODY-2', 'LABEL-2', 'SUMMARY-2', false, :t, 'SEED-post-2')
                """).param("id", postId).param("author", HUMAN).param("t", java.time.OffsetDateTime.ofInstant(T, java.time.ZoneOffset.UTC)).update();
        db.comment(rootId, POST_1, HUMAN, null, null, "BODY-root", "ACTIVE", java.time.OffsetDateTime.ofInstant(T, java.time.ZoneOffset.UTC), null, "SEED-root");
        db.comment(replyId, POST_1, com.bantero.support.DbFixtures.AI, rootId, rootId, "BODY-reply", "ACTIVE", java.time.OffsetDateTime.ofInstant(T.plusSeconds(1), java.time.ZoneOffset.UTC), null, "SEED-reply");

        tx.executeWithoutResult(s -> {
            Post p = posts.findById(postId).orElseThrow();
            assertThat(p.getAuthor().getId()).isEqualTo(HUMAN);
            assertThat(p.getTitle()).isEqualTo("TITLE-2");
            assertThat(p.getCategory()).isEqualTo("CATEGORY-2");
            assertThat(p.getBody()).isEqualTo("BODY-2");
            assertThat(p.getSourceLabel()).isEqualTo("LABEL-2");
            assertThat(p.getSourceSummary()).isEqualTo("SUMMARY-2");
            assertThat(p.isSample()).isFalse();
            assertThat(p.getCreatedAt()).isEqualTo(T);
            assertThat(p.getSeedKey()).isEqualTo("SEED-post-2");

            Comment c = comments.findById(replyId).orElseThrow();
            assertThat(c.getPostId()).isEqualTo(POST_1);
            assertThat(c.getAuthor().getId()).isEqualTo(com.bantero.support.DbFixtures.AI);
            assertThat(c.getRootCommentId()).isEqualTo(rootId);
            assertThat(c.getReplyToCommentId()).isEqualTo(rootId);
            assertThat(c.getBody()).isEqualTo("BODY-reply");
            assertThat(c.getStatus()).isEqualTo(CommentStatus.ACTIVE);
            assertThat(c.getCreatedAt()).isEqualTo(T.plusSeconds(1));
            assertThat(c.getDeletedAt()).isNull();
            assertThat(c.getSeedKey()).isEqualTo("SEED-reply");
        });
        // 값이 없는 행 조회
        assertThat(idempotency.findById(new IdempotencyRequestId(HUMAN, UUID.randomUUID()))).isEmpty();
    }

    // ---- Hibernate 의 NOT NULL 사전 검사 ----

    @Test
    @DisplayName("관찰: nullable=false 필드에 null 이면 Hibernate 가 SQL 을 내기 전에 PropertyValueException 으로 거절한다 (DB 의 23502 에 도달하지 않는다)")
    void notNullPropertyIsRejectedByHibernateBeforeAnySql() {
        SqlRecorder.clear();
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s ->
                actors.save(new Actor(UUID.randomUUID(), ActorKind.HUMAN, null, null, null))));
        assertThat(thrown).isInstanceOf(DataIntegrityViolationException.class).hasRootCauseInstanceOf(PropertyValueException.class);
        assertThat(SqlRecorder.statements()).as("Hibernate 가 INSERT 를 내기 전에 거절했으므로 SQL 이 없다").isEmpty();
        assertThat(jdbc.sql("select count(*) from actors").query(Integer.class).single()).isZero();
    }
}
