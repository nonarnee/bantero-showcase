package com.bantero.idempotency;

import com.bantero.common.NewAwareEntity;
import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * 멱등성 요청 기록. 응답 JSON 은 저장하지 않고 요청 해시와 생성된 댓글 ID 만 둔다(ADR 0003).
 * {@code comment_id} FK 는 DEFERRABLE INITIALLY DEFERRED 라 같은 트랜잭션에서 댓글보다 먼저 삽입할 수 있다.
 */
@Entity
@Table(name = "idempotency_requests")
public class IdempotencyRequest extends NewAwareEntity<IdempotencyRequestId> {

    @EmbeddedId
    private IdempotencyRequestId id;

    @Column(name = "request_hash", nullable = false)
    private byte[] requestHash;

    @Column(name = "comment_id", nullable = false)
    private UUID commentId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected IdempotencyRequest() {}

    public IdempotencyRequest(IdempotencyRequestId id, byte[] requestHash, UUID commentId, Instant createdAt) {
        this.id = id;
        this.requestHash = requestHash;
        this.commentId = commentId;
        this.createdAt = createdAt;
    }

    @Override
    public IdempotencyRequestId getId() {
        return id;
    }

    public byte[] getRequestHash() {
        return requestHash;
    }

    public UUID getCommentId() {
        return commentId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
