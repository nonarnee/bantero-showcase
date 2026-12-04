package com.bantero.db;

import static com.bantero.support.ConstraintAssertions.CHECK_VIOLATION;
import static com.bantero.support.ConstraintAssertions.FOREIGN_KEY_VIOLATION;
import static com.bantero.support.ConstraintAssertions.UNIQUE_VIOLATION;
import static com.bantero.support.ConstraintAssertions.assertAccepted;
import static com.bantero.support.ConstraintAssertions.assertViolation;
import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * RT-09: idempotency_requests 의 PK, FK, 그리고 comment_id FK 의 커밋 시점 검사(DEFERRABLE INITIALLY DEFERRED).
 * 지연 FK 는 트랜잭션을 명시적으로 열고 커밋해야 시험할 수 있다(자동 커밋 문장은 문장 끝에서 곧바로 커밋된다).
 */
class IdempotencyConstraintsTest extends DatabaseTest {

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        db.baseline();
        tx = new TransactionTemplate(transactionManager);
    }

    @Test
    @DisplayName("RT-09 (양성 대조): 같은 (actor_id, key) 가 아니면 요청 행이 여러 개 들어간다")
    void differentKeysAreAccepted() {
        UUID first = db.rootComment(POST_1);
        UUID second = db.rootComment(POST_1);
        assertAccepted(() -> db.idempotencyRequest(HUMAN, UUID.randomUUID(), first));
        assertAccepted(() -> db.idempotencyRequest(HUMAN, UUID.randomUUID(), second));
    }

    @Test
    @DisplayName("RT-09: 같은 댓글을 가리키는 두 번째 요청 행은 uq_idempotency_requests_comment 가 거절한다")
    void sameCommentTwiceIsRejected() {
        UUID comment = db.rootComment(POST_1);
        db.idempotencyRequest(HUMAN, UUID.randomUUID(), comment);
        assertViolation(UNIQUE_VIOLATION, "uq_idempotency_requests_comment",
                () -> db.idempotencyRequest(AI, UUID.randomUUID(), comment));
    }

    @Test
    @DisplayName("RT-09: 해시 길이가 32바이트가 아니면 ck_idempotency_requests_hash_length 가 거절한다 (양성 대조: 32바이트는 통과)")
    void hashLengthMustBe32Bytes() {
        UUID ok = db.rootComment(POST_1);
        assertAccepted(() -> db.idempotencyRequest(HUMAN, UUID.randomUUID(), ok, new byte[32]));
        for (int len : new int[] {0, 31, 33}) {
            UUID c = db.rootComment(POST_1);
            assertViolation(CHECK_VIOLATION, "ck_idempotency_requests_hash_length",
                    () -> db.idempotencyRequest(HUMAN, UUID.randomUUID(), c, new byte[len]));
        }
    }

    @Test
    @DisplayName("RT-09: 같은 (actor_id, key) 의 중복은 pk_idempotency_requests 가 거절한다")
    void duplicateKeyIsRejected() {
        UUID comment = db.rootComment(POST_1);
        UUID other = db.rootComment(POST_1);
        UUID key = UUID.randomUUID();
        db.idempotencyRequest(HUMAN, key, comment);
        // 댓글을 달리해 pk 만 위반하게 한다(같은 댓글이면 uq_idempotency_requests_comment 가 먼저 걸릴 수 있다).
        assertViolation(UNIQUE_VIOLATION, "pk_idempotency_requests", () -> db.idempotencyRequest(HUMAN, key, other));
        // 다른 작성자의 같은 key 는 별개다.
        assertAccepted(() -> db.idempotencyRequest(AI, key, other));
    }

    @Test
    @DisplayName("RT-09: 존재하지 않는 actor 는 fk_idempotency_requests_actor 가 즉시 거절한다")
    void missingActorIsRejected() {
        UUID comment = db.rootComment(POST_1);
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_idempotency_requests_actor",
                () -> db.idempotencyRequest(UUID.randomUUID(), UUID.randomUUID(), comment));
    }

    @Test
    @DisplayName("RT-09 (양성 대조): 요청 행을 먼저, 댓글을 나중에 같은 트랜잭션에서 삽입하고 커밋하면 통과한다")
    void requestBeforeCommentInSameTransactionIsAccepted() {
        UUID key = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        assertAccepted(() -> tx.executeWithoutResult(status -> {
            db.idempotencyRequest(HUMAN, key, commentId);
            db.comment(commentId, POST_1, HUMAN, null, null, "x", "ACTIVE", T0, null, null);
        }));
        assertThat(jdbc.sql("select count(*) from idempotency_requests where key = :k").param("k", key).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("select count(*) from comments where id = :c").param("c", commentId).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("RT-09: 댓글 없이 커밋하면 커밋 시점에 fk_idempotency_requests_comment 가 거절하고 요청 행도 남지 않는다")
    void commitWithoutCommentIsRejectedAtCommit() {
        UUID key = UUID.randomUUID();
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_idempotency_requests_comment", () -> tx.executeWithoutResult(status -> {
            db.idempotencyRequest(HUMAN, key, UUID.randomUUID()); // 이 문장 자체는 실패하지 않는다(지연 검사)
        }));
        assertThat(jdbc.sql("select count(*) from idempotency_requests").query(Integer.class).single()).isZero();
    }
}
