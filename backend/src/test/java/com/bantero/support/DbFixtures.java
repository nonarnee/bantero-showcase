package com.bantero.support;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 서비스를 거치지 않고 SQL 로 직접 행을 넣는 테스트 픽스처. DB 제약만 시험하려는 목적이라 일부러 단순하다.
 * 반환값은 삽입한 행의 id 다.
 */
public final class DbFixtures {

    public static final UUID HUMAN = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    public static final UUID AI = UUID.fromString("00000000-0000-0000-0000-0000000000a2");
    public static final UUID POST_1 = UUID.fromString("00000000-0000-0000-0000-0000000000b1");
    public static final UUID POST_2 = UUID.fromString("00000000-0000-0000-0000-0000000000b2");

    public static final OffsetDateTime T0 = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private final JdbcClient jdbc;

    public DbFixtures(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 사람 1명, AI 1명, 게시글 2개를 만든다. */
    public DbFixtures baseline() {
        actor(HUMAN, "HUMAN", "주말감자", null);
        actor(AI, "AI", "나사", null);
        post(POST_1, HUMAN, null);
        post(POST_2, HUMAN, null);
        return this;
    }

    public UUID actor(UUID id, String kind, String displayName, String seedKey) {
        jdbc.sql("insert into actors(id, kind, display_name, seed_key) values (:id, :kind, :name, :seedKey)")
                .param("id", id).param("kind", kind).param("name", displayName).param("seedKey", seedKey)
                .update();
        return id;
    }

    public UUID post(UUID id, UUID authorId, String seedKey) {
        jdbc.sql("""
                insert into posts(id, author_id, title, category, body, created_at, seed_key)
                values (:id, :authorId, 't', 'c', 'b', :createdAt, :seedKey)
                """)
                .param("id", id).param("authorId", authorId).param("createdAt", T0).param("seedKey", seedKey)
                .update();
        return id;
    }

    /** 모든 컬럼을 직접 지정하는 범용 삽입. null 은 SQL NULL 이다. */
    public UUID comment(UUID id, UUID postId, UUID authorId, UUID rootId, UUID replyToId,
                        String body, String status, OffsetDateTime createdAt, OffsetDateTime deletedAt, String seedKey) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", id);
        p.put("postId", postId);
        p.put("authorId", authorId);
        p.put("rootId", rootId);
        p.put("replyToId", replyToId);
        p.put("body", body);
        p.put("status", status);
        p.put("createdAt", createdAt);
        p.put("deletedAt", deletedAt);
        p.put("seedKey", seedKey);
        jdbc.sql("""
                insert into comments(id, post_id, author_id, root_comment_id, reply_to_comment_id,
                                     body, status, created_at, deleted_at, seed_key)
                values (:id, :postId, :authorId, :rootId, :replyToId, :body, :status, :createdAt, :deletedAt, :seedKey)
                """)
                .params(p).update();
        return id;
    }

    /** 정상 원댓글(ACTIVE). */
    public UUID rootComment(UUID postId) {
        return comment(UUID.randomUUID(), postId, HUMAN, null, null, "root", "ACTIVE", T0, null, null);
    }

    /** 정상 답글(ACTIVE). root 는 스레드의 원댓글, parent 는 직접 부모. */
    public UUID reply(UUID postId, UUID rootId, UUID parentId) {
        return comment(UUID.randomUUID(), postId, AI, rootId, parentId, "reply", "ACTIVE", T0.plusSeconds(1), null, null);
    }

    public UUID idempotencyRequest(UUID actorId, UUID key, UUID commentId) {
        return idempotencyRequest(actorId, key, commentId, new byte[32]);
    }

    public UUID idempotencyRequest(UUID actorId, UUID key, UUID commentId, byte[] hash) {
        jdbc.sql("insert into idempotency_requests(actor_id, key, request_hash, comment_id) values (:a, :k, :h, :c)")
                .param("a", actorId).param("k", key).param("h", hash).param("c", commentId)
                .update();
        return key;
    }
}
