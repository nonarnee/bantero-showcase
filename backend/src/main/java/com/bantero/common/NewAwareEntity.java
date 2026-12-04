package com.bantero.common;

import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

/**
 * 앱이 UUID 를 직접 할당하는 엔티티의 공통 기반.
 *
 * <p>Spring Data 의 {@code save()} 는 식별자가 null 이 아니면 "신규가 아님"으로 보고 {@code merge} 를 호출해
 * 불필요한 선행 SELECT 를 낸다(스파이크 S2: SELECT + INSERT 2문장). {@link Persistable#isNew()} 로 신규임을 알려
 * {@code persist} 경로(INSERT 1문장)를 타게 한다. 영속화되거나 조회된 뒤에는 신규가 아니다.
 */
@MappedSuperclass
public abstract class NewAwareEntity<ID> implements Persistable<ID> {

    @Transient
    private boolean newEntity = true;

    @Override
    public boolean isNew() {
        return newEntity;
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }
}
