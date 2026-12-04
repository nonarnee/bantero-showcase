package com.bantero.actor;

import com.bantero.common.NewAwareEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

/** 사람 또는 AI 작성자. 스키마: V1__create_core_schema.sql 의 actors. */
@Entity
@Table(name = "actors")
public class Actor extends NewAwareEntity<UUID> {

    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ActorKind kind;

    @Column(name = "display_name", nullable = false)
    private String displayName;

    @Column(name = "avatar_url")
    private String avatarUrl;

    @Column(name = "seed_key")
    private String seedKey;

    protected Actor() {}

    public Actor(UUID id, ActorKind kind, String displayName, String avatarUrl, String seedKey) {
        this.id = id;
        this.kind = kind;
        this.displayName = displayName;
        this.avatarUrl = avatarUrl;
        this.seedKey = seedKey;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public ActorKind getKind() {
        return kind;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getAvatarUrl() {
        return avatarUrl;
    }

    public String getSeedKey() {
        return seedKey;
    }
}
