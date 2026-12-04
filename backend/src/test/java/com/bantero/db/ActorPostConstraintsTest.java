package com.bantero.db;

import static com.bantero.support.ConstraintAssertions.CHECK_VIOLATION;
import static com.bantero.support.ConstraintAssertions.FOREIGN_KEY_VIOLATION;
import static com.bantero.support.ConstraintAssertions.UNIQUE_VIOLATION;
import static com.bantero.support.ConstraintAssertions.assertAccepted;
import static com.bantero.support.ConstraintAssertions.assertViolation;
import static com.bantero.support.DbFixtures.HUMAN;
import static com.bantero.support.DbFixtures.POST_1;
import static com.bantero.support.DbFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;

import com.bantero.support.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** RT-08: actors·posts·comments 의 CHECK, FK, seed_key UNIQUE. 서비스를 우회한 직접 INSERT. */
class ActorPostConstraintsTest extends DatabaseTest {

    @Test
    @DisplayName("RT-08 (양성 대조): kind 가 HUMAN/AI 이면 통과한다")
    void validActorKindsAreAccepted() {
        assertAccepted(() -> db.actor(UUID.randomUUID(), "HUMAN", "사람", null));
        assertAccepted(() -> db.actor(UUID.randomUUID(), "AI", "에이아이", null));
    }

    @Test
    @DisplayName("RT-08: 알 수 없는 actors.kind 는 ck_actors_kind 가 거절한다")
    void unknownActorKindIsRejected() {
        assertViolation(CHECK_VIOLATION, "ck_actors_kind", () -> db.actor(UUID.randomUUID(), "BOT", "봇", null));
    }

    @Test
    @DisplayName("RT-08: seed_key 는 NULL 이 여러 개여도 통과하지만 같은 값이 두 번이면 uq_actors_seed_key 가 거절한다")
    void actorSeedKeyIsUniqueButNullable() {
        assertAccepted(() -> db.actor(UUID.randomUUID(), "HUMAN", "a", null));
        assertAccepted(() -> db.actor(UUID.randomUUID(), "HUMAN", "b", null));
        db.actor(UUID.randomUUID(), "HUMAN", "c", "seed-actor-1");
        assertViolation(UNIQUE_VIOLATION, "uq_actors_seed_key", () -> db.actor(UUID.randomUUID(), "HUMAN", "d", "seed-actor-1"));
    }

    @Test
    @DisplayName("RT-08: 존재하지 않는 작성자의 게시글은 fk_posts_author 가 거절한다 (양성 대조 포함)")
    void postAuthorMustExist() {
        db.actor(HUMAN, "HUMAN", "주말감자", null);
        assertAccepted(() -> db.post(UUID.randomUUID(), HUMAN, null));
        assertViolation(FOREIGN_KEY_VIOLATION, "fk_posts_author", () -> db.post(UUID.randomUUID(), UUID.randomUUID(), null));
    }

    @Test
    @DisplayName("RT-08: posts.seed_key 와 comments.seed_key 중복은 각각 uq_posts_seed_key / uq_comments_seed_key 가 거절한다")
    void postAndCommentSeedKeysAreUnique() {
        db.baseline();
        db.post(UUID.randomUUID(), HUMAN, "seed-post-1");
        assertViolation(UNIQUE_VIOLATION, "uq_posts_seed_key", () -> db.post(UUID.randomUUID(), HUMAN, "seed-post-1"));

        db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "x", "ACTIVE", T0, null, "seed-comment-1");
        assertViolation(UNIQUE_VIOLATION, "uq_comments_seed_key",
                () -> db.comment(UUID.randomUUID(), POST_1, HUMAN, null, null, "y", "ACTIVE", T0, null, "seed-comment-1"));
    }

    @Test
    @DisplayName("RT-08: 게시글·댓글에 like_count 가 없다 (generated_by_job_id 는 3단계 V2 가 추가했으므로 제외)")
    void noStage3ColumnsLeaked() {
        Integer leaked = jdbc.sql("""
                select count(*) from information_schema.columns
                where table_schema = 'public' and column_name = 'like_count'
                """).query(Integer.class).single();
        assertThat(leaked).isZero();
    }
}
