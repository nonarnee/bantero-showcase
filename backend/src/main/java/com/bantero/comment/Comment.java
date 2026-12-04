package com.bantero.comment;

import com.bantero.actor.Actor;
import com.bantero.common.NewAwareEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * 댓글(원댓글과 답글). 스키마: V1__create_core_schema.sql 의 comments.
 *
 * <p>DB 에는 3컬럼 복합 FK {@code fk_comments_thread (post_id, root_comment_id, reply_to_comment_id) → comments(post_id, thread_root, id)} 가 있다
 * ({@code thread_root} 는 생성 컬럼이라 매핑하지 않는다). Hibernate 는 FK 를
 * 소유하지 않는다: {@code post_id}, {@code root_comment_id}, {@code reply_to_comment_id} 는 스칼라 UUID 로 매핑하고, 같은 컬럼의
 * 읽기 전용 연관({@code root}, {@code replyTo})을 겹쳐 둔다(insertable/updatable=false). 그래서 Flyway 제약이 유일한 규칙이다.
 * 답글의 {@code createdAt} 은 부모보다 엄격히 커야 하며(ADR 0005) 이는 DB 가 막지 못하므로 삽입 경로가 보장한다.
 */
@Entity
@Table(name = "comments")
public class Comment extends NewAwareEntity<UUID> {

    @Id
    private UUID id;

    @Column(name = "post_id", nullable = false)
    private UUID postId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "author_id", nullable = false)
    private Actor author;

    @Column(name = "root_comment_id")
    private UUID rootCommentId;

    @Column(name = "reply_to_comment_id")
    private UUID replyToCommentId;

    /** 읽기 전용. 값은 {@link #rootCommentId} 로만 바꾼다. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "root_comment_id", insertable = false, updatable = false)
    private Comment root;

    /** 읽기 전용. 값은 {@link #replyToCommentId} 로만 바꾼다. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reply_to_comment_id", insertable = false, updatable = false)
    private Comment replyTo;

    @Column
    private String body;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private CommentStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "seed_key")
    private String seedKey;

    /** AI 가 만든 댓글이면 그 작업의 id. 읽기 전용으로만 쓴다(Comment.generation 계산). 이 엔티티가 값을 쓰는 경로는 없다(AI 댓글 INSERT 는 PR ③ 의 네이티브 SQL). */
    @Column(name = "generated_by_job_id", insertable = false, updatable = false)
    private UUID generatedByJobId;

    protected Comment() {}

    public Comment(UUID id, UUID postId, Actor author, UUID rootCommentId, UUID replyToCommentId,
                   String body, CommentStatus status, Instant createdAt, Instant deletedAt, String seedKey) {
        this.id = id;
        this.postId = postId;
        this.author = author;
        this.rootCommentId = rootCommentId;
        this.replyToCommentId = replyToCommentId;
        this.body = body;
        this.status = status;
        this.createdAt = createdAt;
        this.deletedAt = deletedAt;
        this.seedKey = seedKey;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getGeneratedByJobId() {
        return generatedByJobId;
    }

    public UUID getPostId() {
        return postId;
    }

    public Actor getAuthor() {
        return author;
    }

    public UUID getRootCommentId() {
        return rootCommentId;
    }

    public UUID getReplyToCommentId() {
        return replyToCommentId;
    }

    /** 프록시일 수 있다. 값은 필드가 아니라 getter 로 읽는다. */
    public Comment getRoot() {
        return root;
    }

    /** 프록시일 수 있다. 값은 필드가 아니라 getter 로 읽는다. */
    public Comment getReplyTo() {
        return replyTo;
    }

    public String getBody() {
        return body;
    }

    public CommentStatus getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public String getSeedKey() {
        return seedKey;
    }
}
