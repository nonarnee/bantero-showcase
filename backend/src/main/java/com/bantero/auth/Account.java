package com.bantero.auth;

import com.bantero.common.NewAwareEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * 사람 계정. 스키마: V3__create_accounts.sql 의 accounts(CEO 승인 2026-12-03). 사람 계정은 HUMAN actor 에만 묶인다(복합 FK).
 * 이 단계(PR-1(b-2))에는 계정을 만드는 운영 경로가 없다(가입은 PR-1(c)). 로그인 조회와 시험만 쓴다.
 */
@Entity
@Table(name = "accounts")
public class Account extends NewAwareEntity<UUID> {

    @Id
    private UUID id;

    @Column(name = "actor_id", nullable = false)
    private UUID actorId;

    /** DB 기본값 'HUMAN' 을 쓴다. 평범한 필드면 Hibernate 가 INSERT 에 NULL 을 명시해 NOT NULL 위반(23502)이 난다. */
    @Column(name = "actor_kind", insertable = false, updatable = false)
    private String actorKind;

    @Column(name = "email", nullable = false)
    private String email;

    @Column(name = "email_canonical", nullable = false)
    private String emailCanonical;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Column(name = "terms_version", nullable = false)
    private String termsVersion;

    @Column(name = "terms_accepted_at", nullable = false)
    private Instant termsAcceptedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "password_changed_at", nullable = false)
    private Instant passwordChangedAt;

    @Column(name = "suspended_at")
    private Instant suspendedAt;

    protected Account() {}

    public Account(UUID id, UUID actorId, String email, String emailCanonical, String passwordHash, String termsVersion,
            Instant termsAcceptedAt, Instant createdAt, Instant passwordChangedAt) {
        this.id = id;
        this.actorId = actorId;
        this.email = email;
        this.emailCanonical = emailCanonical;
        this.passwordHash = passwordHash;
        this.termsVersion = termsVersion;
        this.termsAcceptedAt = termsAcceptedAt;
        this.createdAt = createdAt;
        this.passwordChangedAt = passwordChangedAt;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getActorId() {
        return actorId;
    }

    public String getEmail() {
        return email;
    }

    public String getEmailCanonical() {
        return emailCanonical;
    }

    String getPasswordHash() {
        return passwordHash;
    }

    public String getTermsVersion() {
        return termsVersion;
    }

    public Instant getTermsAcceptedAt() {
        return termsAcceptedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getPasswordChangedAt() {
        return passwordChangedAt;
    }

    public Instant getSuspendedAt() {
        return suspendedAt;
    }

    /** 비밀번호 해시는 toString·로그에 나오지 않는다. */
    @Override
    public String toString() {
        return "Account[id=" + id + "]";
    }
}
