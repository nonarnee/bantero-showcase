package com.bantero.idempotency;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface IdempotencyRequestRepository extends JpaRepository<IdempotencyRequest, IdempotencyRequestId> {

    /** 이미 저장된 요청의 해시와 댓글 id. */
    interface Claimed {
        byte[] getRequestHash();

        UUID getCommentId();
    }

    /**
     * 키 선점. 삽입되면 1, 같은 (actor, key) 가 있으면 0 이다. 충돌한 행이 아직 커밋 전이면 선점자의 커밋·롤백까지 기다린 뒤 판정한다.
     * JPA save 후 예외를 잡아 계속하는 방식은 쓰지 않는다(예외 뒤 트랜잭션이 중단 상태가 된다, 계약 §4).
     */
    @Modifying
    @Query(value = """
            insert into idempotency_requests (actor_id, key, request_hash, comment_id)
            values (:actorId, :key, :hash, :commentId)
            on conflict (actor_id, key) do nothing
            """, nativeQuery = true)
    int claim(UUID actorId, UUID key, byte[] hash, UUID commentId);

    @Query(value = "select request_hash as requestHash, comment_id as commentId from idempotency_requests where actor_id = :actorId and key = :key", nativeQuery = true)
    Optional<Claimed> findClaimed(UUID actorId, UUID key);
}
