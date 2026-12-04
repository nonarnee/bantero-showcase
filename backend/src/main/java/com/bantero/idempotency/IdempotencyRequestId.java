package com.bantero.idempotency;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.io.Serializable;
import java.util.UUID;

/** 복합 기본키 (actor_id, key). 프로퍼티 이름은 HQL 의 key() 함수와 겹치지 않도록 requestKey 로 하고 컬럼 이름은 그대로 key 다. */
@Embeddable
public record IdempotencyRequestId(
        @Column(name = "actor_id", nullable = false) UUID actorId,
        @Column(name = "key", nullable = false) UUID requestKey) implements Serializable {}
