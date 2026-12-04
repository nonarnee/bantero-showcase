package com.bantero.persistence;

import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static org.assertj.core.api.Assertions.assertThat;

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
import com.bantero.support.SqlRecorder;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * RT-30: 앱이 UUID 를 할당한 신규 엔티티를 {@code repository.save()} 로 저장할 때 불필요한 선행 SELECT 가 없다(persist 경로).
 * Hibernate 가 실제로 낸 SQL 을 {@link SqlRecorder} 로 기록해 단언하고 리포트에 출력한다.
 * 대조군으로 같은 신규 엔티티를 {@code em.merge()} 하면 SELECT 가 나가는 것을 보여 기록기가 SELECT 를 잡아낼 수 있음을 증명한다.
 */
class PersistPathTest extends DatabaseTest {

    private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    @Autowired ActorRepository actors;
    @Autowired PostRepository posts;
    @Autowired CommentRepository comments;
    @Autowired IdempotencyRequestRepository idempotency;
    @Autowired EntityManager em;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        SqlRecorder.clear();
    }

    private static boolean isSelect(String sql) {
        return sql.trim().toLowerCase().startsWith("select");
    }

    @Test
    @DisplayName("RT-30: 신규 Actor 의 save() 는 INSERT 1문장이고 SELECT 가 없다")
    void saveNewActorIssuesOnlyInsert() {
        tx.executeWithoutResult(s -> actors.save(new Actor(UUID.randomUUID(), ActorKind.HUMAN, "사람", null, null)));
        SqlRecorder.print("save Actor");
        List<String> sql = SqlRecorder.statements();
        assertThat(sql).hasSize(1);
        assertThat(sql.get(0)).startsWith("insert into actors");
    }

    @Test
    @DisplayName("RT-30: 신규 Post·Comment 의 save() 는 작성자 getReferenceById 와 함께 INSERT 만 낸다 (SELECT 없음)")
    void saveNewPostAndCommentIssueOnlyInserts() {
        db.actor(HUMAN, "HUMAN", "주말감자", null);   // JDBC 로 준비(Hibernate 기록 대상 아님)
        SqlRecorder.clear();
        UUID postId = UUID.randomUUID();
        tx.executeWithoutResult(s -> {
            Actor author = actors.getReferenceById(HUMAN);   // 프록시 참조: SELECT 없음
            posts.save(new Post(postId, author, "제목", "분류", "본문", null, null, false, T, null));
            comments.save(new Comment(UUID.randomUUID(), postId, author, null, null, "첫 댓글", CommentStatus.ACTIVE, T.plusSeconds(1), null, null));
        });
        SqlRecorder.print("save Post + Comment");
        List<String> sql = SqlRecorder.statements();
        assertThat(sql).noneMatch(PersistPathTest::isSelect);
        assertThat(sql).hasSize(2);
        assertThat(sql.get(0)).startsWith("insert into posts");
        assertThat(sql.get(1)).startsWith("insert into comments");
    }

    @Test
    @DisplayName("RT-30: 복합 기본키 IdempotencyRequest 도 save() 가 INSERT 만 낸다 (요청 행을 댓글보다 먼저 저장해도 지연 FK 로 커밋된다)")
    void saveNewIdempotencyRequestIssuesOnlyInsert() {
        db.baseline();
        SqlRecorder.clear();
        UUID commentId = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        tx.executeWithoutResult(s -> {
            idempotency.save(new IdempotencyRequest(new IdempotencyRequestId(HUMAN, key), new byte[32], commentId, T));
            comments.save(new Comment(commentId, POST_1, actors.getReferenceById(HUMAN), null, null, "댓글", CommentStatus.ACTIVE, T, null, null));
        });
        SqlRecorder.print("save IdempotencyRequest + Comment");
        List<String> sql = SqlRecorder.statements();
        assertThat(sql).noneMatch(PersistPathTest::isSelect);
        assertThat(sql).hasSize(2);
        assertThat(sql.get(0)).startsWith("insert into idempotency_requests");
        assertThat(jdbc.sql("select count(*) from idempotency_requests where key = :k").param("k", key).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("RT-30 (대조군): 같은 신규 엔티티를 em.merge() 하면 선행 SELECT 가 나간다 — 기록기가 SELECT 를 잡아낼 수 있다")
    void mergeOfNewEntityIssuesSelectFirst() {
        tx.executeWithoutResult(s -> em.merge(new Actor(UUID.randomUUID(), ActorKind.AI, "에이아이", null, null)));
        SqlRecorder.print("merge Actor (control)");
        List<String> sql = SqlRecorder.statements();
        assertThat(sql).hasSize(2);
        assertThat(sql.get(0)).startsWith("select");
        assertThat(sql.get(1)).startsWith("insert into actors");
    }

    @Test
    @DisplayName("RT-30: persist·조회 후에는 신규가 아니다 — 저장된 엔티티를 다시 save() 하면 INSERT 를 반복하지 않는다")
    void entityIsNotNewAfterPersistAndLoad() {
        UUID id = UUID.randomUUID();
        Actor saved = tx.execute(s -> actors.save(new Actor(id, ActorKind.HUMAN, "사람", null, null)));
        assertThat(saved.isNew()).isFalse();
        Actor loaded = tx.execute(s -> actors.findById(id).orElseThrow());
        assertThat(loaded.isNew()).isFalse();
        // 신규 플래그가 남아 있다면 PK 중복 INSERT 가 시도되어 예외가 났을 것이다.
        assertThat(actors.count()).isEqualTo(1);
        // 같은 값을 가진 '새' 객체를 save() 하면 신규로 취급되어 INSERT 를 시도하고 PK 충돌이 난다(merge 가 아님을 확인).
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.executeWithoutResult(s -> actors.save(new Actor(id, ActorKind.HUMAN, "사람", null, null))))
                .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class);
    }

    @Test
    @DisplayName("RT-30 (참고): AI 작성자 등 다른 actor 도 같은 경로를 쓴다")
    void aiActorUsesSamePath() {
        tx.executeWithoutResult(s -> actors.save(new Actor(AI, ActorKind.AI, "나사", null, "seed-ai")));
        assertThat(SqlRecorder.statements()).hasSize(1);
    }
}
