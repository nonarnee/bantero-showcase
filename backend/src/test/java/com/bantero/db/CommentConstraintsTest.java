package com.bantero.db;

import static com.bantero.support.ConstraintAssertions.CHECK_VIOLATION;
import static com.bantero.support.ConstraintAssertions.FOREIGN_KEY_VIOLATION;
import static com.bantero.support.ConstraintAssertions.assertAccepted;
import static com.bantero.support.ConstraintAssertions.assertViolation;
import static com.bantero.support.DbFixtures.AI;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.POST_2;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DatabaseTest;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * RT-02 ~ RT-06: comments 테이블의 DB 제약. 서비스를 우회한 직접 INSERT 로 시험한다.
 * 각 위반 테스트는 하나의 제약만 걸리도록 입력을 만들고, 위반된 제약 이름과 SQLState 를 단언한다.
 */
class CommentConstraintsTest extends DatabaseTest {

    @BeforeEach
    void baseline() {
        db.baseline();
    }

    // ---- RT-02: 복합 FK ----

    @Test
    @DisplayName("RT-02 (양성 대조): 같은 게시글의 원댓글 아래 답글은 통과한다")
    void replyWithinSamePostIsAccepted() {
        UUID root = db.rootComment(POST_1);
        assertAccepted(() -> db.reply(POST_1, root, root));
    }

    @Test
    @DisplayName("RT-02: 다른 게시글의 댓글을 reply_to_comment_id 로 지정하면 fk_comments_thread 가 거절한다")
    void replyToFromOtherPostIsRejected() {
        UUID rootInPost1 = db.rootComment(POST_1);
        UUID rootInPost2 = db.rootComment(POST_2);
        // 루트는 같은 게시글(POST_2)로 두어 reply_to 만 위반하게 한다.
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread",
                () -> db.comment(UUID.randomUUID(), POST_2, AI, rootInPost2, rootInPost1, "x", "ACTIVE", T0.plusSeconds(1), null, null));
    }

    @Test
    @DisplayName("RT-02: 다른 게시글의 댓글을 root_comment_id 로 지정하면 fk_comments_thread 가 거절한다")
    void rootFromOtherPostIsRejected() {
        UUID rootInPost1 = db.rootComment(POST_1);
        UUID rootInPost2 = db.rootComment(POST_2);
        // reply_to 는 같은 게시글(POST_2)로 두어 root 만 위반하게 한다.
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread",
                () -> db.comment(UUID.randomUUID(), POST_2, AI, rootInPost1, rootInPost2, "x", "ACTIVE", T0.plusSeconds(1), null, null));
    }

    @Test
    @DisplayName("RT-02: 존재하지 않는 부모 댓글을 지정하면 fk_comments_thread 가 거절한다")
    void missingParentIsRejected() {
        UUID root = db.rootComment(POST_1);
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread",
                () -> db.comment(UUID.randomUUID(), POST_1, AI, root, UUID.randomUUID(), "x", "ACTIVE", T0.plusSeconds(1), null, null));
    }

    @Test
    @DisplayName("RT-07: 루트로 지정한 댓글이 답글이면 fk_comments_thread 가 거절한다")
    void rootThatIsAReplyIsRejected() {
        UUID root = db.rootComment(POST_1);
        UUID reply = db.reply(POST_1, root, root);
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread",
                () -> db.comment(UUID.randomUUID(), POST_1, AI, reply, reply, "x", "ACTIVE", T0.plusSeconds(2), null, null));
    }

    @Test
    @DisplayName("RT-07: 부모가 루트와 다른 스레드에 속하면 fk_comments_thread 가 거절한다")
    void parentFromOtherThreadIsRejected() {
        UUID root = db.rootComment(POST_1);
        UUID otherRoot = db.rootComment(POST_1);
        UUID reply = db.reply(POST_1, root, root);
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread",
                () -> db.comment(UUID.randomUUID(), POST_1, AI, otherRoot, reply, "x", "ACTIVE", T0.plusSeconds(2), null, null));
    }

    @Test
    @DisplayName("RT-07: UPDATE 로 답글의 루트를 다른 스레드로 바꾸면 fk_comments_thread 가 거절한다")
    void updatingRootToOtherThreadIsRejected() {
        UUID root = db.rootComment(POST_1);
        UUID otherRoot = db.rootComment(POST_1);
        UUID reply = db.reply(POST_1, root, root);
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread",
                () -> jdbc.sql("update comments set root_comment_id = :r where id = :id").param("r", otherRoot).param("id", reply).update());
    }

    @Test
    @DisplayName("RT-07: 자식이 있는 원댓글을 UPDATE 로 답글로 바꾸면 fk_comments_thread 가 거절한다")
    void turningParentRootIntoReplyIsRejected() {
        UUID root = db.rootComment(POST_1);
        UUID otherRoot = db.rootComment(POST_1);
        db.reply(POST_1, root, root);
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_thread",
                () -> jdbc.sql("update comments set root_comment_id = :o, reply_to_comment_id = :o where id = :id")
                        .param("o", otherRoot).param("id", root).update());
    }

    @Test
    @DisplayName("RT-02: 존재하지 않는 게시글·작성자는 fk_comments_post / fk_comments_author 가 거절한다")
    void missingPostOrAuthorIsRejected() {
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_post",
                () -> db.comment(UUID.randomUUID(), UUID.randomUUID(), HUMAN, null, null, "x", "ACTIVE", T0, null, null));
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_comments_author",
                () -> db.comment(UUID.randomUUID(), POST_1, UUID.randomUUID(), null, null, "x", "ACTIVE", T0, null, null));
    }

    // ---- RT-03: 원댓글 NULL 처리 ----

    @Test
    @DisplayName("RT-03 (양성 대조): 원댓글은 root_comment_id·reply_to_comment_id 가 둘 다 NULL 이어도 복합 FK 에 걸리지 않는다")
    void rootCommentWithNullParentColumnsIsAccepted() {
        assertAccepted(() -> db.rootComment(POST_1));
    }

    @Test
    @DisplayName("RT-03: root_comment_id 만 NULL 이면 ck_comments_root_reply_both_or_neither 가 거절한다")
    void onlyRootNullIsRejected() {
        UUID root = db.rootComment(POST_1);
        assertViolation(CHECK_VIOLATION, "ck_comments_root_reply_both_or_neither",
                () -> db.comment(UUID.randomUUID(), POST_1, AI, null, root, "x", "ACTIVE", T0.plusSeconds(1), null, null));
    }

    @Test
    @DisplayName("RT-03: reply_to_comment_id 만 NULL 이면 ck_comments_root_reply_both_or_neither 가 거절한다")
    void onlyReplyToNullIsRejected() {
        UUID root = db.rootComment(POST_1);
        assertViolation(CHECK_VIOLATION, "ck_comments_root_reply_both_or_neither",
                () -> db.comment(UUID.randomUUID(), POST_1, AI, root, null, "x", "ACTIVE", T0.plusSeconds(1), null, null));
    }

    // ---- RT-04: 자기 참조 ----

    @Test
    @DisplayName("RT-04: reply_to_comment_id 가 자기 자신이면 ck_comments_reply_not_self 가 거절한다")
    void replyToSelfIsRejected() {
        UUID root = db.rootComment(POST_1);
        UUID self = UUID.randomUUID();
        assertViolation(CHECK_VIOLATION, "ck_comments_reply_not_self",
                () -> db.comment(self, POST_1, AI, root, self, "x", "ACTIVE", T0.plusSeconds(1), null, null));
    }

    @Test
    @DisplayName("RT-04: root_comment_id 가 자기 자신이면 ck_comments_root_not_self 가 거절한다")
    void rootIsSelfIsRejected() {
        UUID root = db.rootComment(POST_1);
        UUID self = UUID.randomUUID();
        assertViolation(CHECK_VIOLATION, "ck_comments_root_not_self",
                () -> db.comment(self, POST_1, AI, self, root, "x", "ACTIVE", T0.plusSeconds(1), null, null));
    }

    // ---- RT-05: 상태·본문·deleted_at 조합 ----

    static Stream<Arguments> validStates() {
        return Stream.of(
                Arguments.of("ACTIVE", "본문", null),
                Arguments.of("DELETED", null, T0.plusSeconds(5)));
    }

    static Stream<Arguments> invalidStates() {
        return Stream.of(
                Arguments.of("ACTIVE", null, null),                 // 본문 없는 ACTIVE
                Arguments.of("ACTIVE", "본문", T0.plusSeconds(5)),   // 삭제 시각이 있는 ACTIVE
                Arguments.of("ACTIVE", null, T0.plusSeconds(5)),
                Arguments.of("DELETED", "본문", T0.plusSeconds(5)),  // 본문이 남은 DELETED
                Arguments.of("DELETED", "본문", null),
                Arguments.of("DELETED", null, null));                // 삭제 시각 없는 DELETED
    }

    @ParameterizedTest(name = "RT-05 (양성 대조): status={0}, body={1}, deleted_at={2} 는 통과한다")
    @MethodSource("validStates")
    void validStateIsAccepted(String status, String body, OffsetDateTime deletedAt) {
        assertAccepted(() -> db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, body, status, T0, deletedAt, null));
    }

    @ParameterizedTest(name = "RT-05: status={0}, body={1}, deleted_at={2} 는 ck_comments_state 가 거절한다")
    @MethodSource("invalidStates")
    void invalidStateIsRejected(String status, String body, OffsetDateTime deletedAt) {
        assertViolation(CHECK_VIOLATION, "ck_comments_state",
                () -> db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, body, status, T0, deletedAt, null));
    }

    @Test
    @DisplayName("RT-05: 알 수 없는 status 는 ck_comments_state 가 거절한다 (ck_comments_status 는 이에 논리적으로 포함되는 중복 제약)")
    void unknownStatusIsRejected() {
        // ARCHIVED 는 ck_comments_state 의 두 분기(ACTIVE/DELETED) 어디에도 해당하지 않으므로 ck_comments_status 와 동시에 위반한다.
        // 관찰(PostgreSQL 17.11): 보고되는 이름은 ck_comments_state 였고, ck_comments_status 단독으로는 한 번도 보고되지 않았다.
        // 따라서 ck_comments_status 는 독립적으로 시험할 수 없다. 계약이 명시한 제약이라 유지하되 중복임을 여기에 기록한다.
        assertViolation(CHECK_VIOLATION, "ck_comments_state",
                () -> db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "본문", "ARCHIVED", T0, null, null));
    }

    // ---- RT-06: 본문 길이 (코드 포인트) ----

    @Test
    @DisplayName("RT-06 (양성 대조): 이모지 1000개(코드 포인트 1000, 4000바이트)는 통과한다")
    void thousandCodePointsAreAccepted() {
        String body = "😀".repeat(1000);
        assertThat(body.codePointCount(0, body.length())).isEqualTo(1000);
        assertAccepted(() -> db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, body, "ACTIVE", T0, null, null));
    }

    @Test
    @DisplayName("RT-06: 이모지 1001개는 ck_comments_body_length 가 거절한다 (UTF-16 길이가 아니라 코드 포인트 기준)")
    void thousandAndOneCodePointsAreRejected() {
        String body = "😀".repeat(1001);
        assertViolation(CHECK_VIOLATION, "ck_comments_body_length",
                () -> db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, body, "ACTIVE", T0, null, null));
    }

    @Test
    @DisplayName("RT-06: 빈 문자열 본문은 ck_comments_body_length 가 거절한다")
    void emptyBodyIsRejected() {
        assertViolation(CHECK_VIOLATION, "ck_comments_body_length",
                () -> db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "", "ACTIVE", T0, null, null));
    }

    // ---- created_at 명시 (기본값 없음) ----

    @Test
    @DisplayName("RT-08: created_at 을 명시하지 않은 삽입은 NOT NULL 위반(23502)으로 거절된다 (기본값을 두지 않았다)")
    void createdAtMustBeExplicit() {
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> jdbc.sql(
                "insert into comments(id, post_id, author_id, body, status) values (:id, :post, :author, 'x', 'ACTIVE')")
                .param("id", UUID.randomUUID()).param("post", POST_1).param("author", HUMAN).update());
        assertThat(thrown).isNotNull();
        org.postgresql.util.PSQLException pg = null;
        for (Throwable c = thrown; c != null && pg == null; c = c.getCause()) {
            if (c instanceof org.postgresql.util.PSQLException p) {
                pg = p;
            }
        }
        assertThat((Throwable) pg).isNotNull();
        assertThat(pg.getSQLState()).isEqualTo("23502");
        assertThat(pg.getServerErrorMessage().getColumn()).isEqualTo("created_at");
    }
}
