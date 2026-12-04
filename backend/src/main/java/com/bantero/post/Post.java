package com.bantero.post;

import com.bantero.actor.Actor;
import com.bantero.common.NewAwareEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** 게시글. 스키마: V1__create_core_schema.sql 의 posts. 작성 시각은 호출자가 명시한다(DB 기본값 없음). */
@Entity
@Table(name = "posts")
public class Post extends NewAwareEntity<UUID> {

    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "author_id", nullable = false)
    private Actor author;

    @Column(nullable = false)
    private String title;

    @Column(nullable = false)
    private String category;

    @Column(nullable = false)
    private String body;

    @Column(name = "source_label")
    private String sourceLabel;

    @Column(name = "source_summary")
    private String sourceSummary;

    @Column(name = "is_sample", nullable = false)
    private boolean sample;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "seed_key")
    private String seedKey;

    protected Post() {}

    public Post(UUID id, Actor author, String title, String category, String body,
                String sourceLabel, String sourceSummary, boolean sample, Instant createdAt, String seedKey) {
        this.id = id;
        this.author = author;
        this.title = title;
        this.category = category;
        this.body = body;
        this.sourceLabel = sourceLabel;
        this.sourceSummary = sourceSummary;
        this.sample = sample;
        this.createdAt = createdAt;
        this.seedKey = seedKey;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public Actor getAuthor() {
        return author;
    }

    public String getTitle() {
        return title;
    }

    public String getCategory() {
        return category;
    }

    public String getBody() {
        return body;
    }

    public String getSourceLabel() {
        return sourceLabel;
    }

    public String getSourceSummary() {
        return sourceSummary;
    }

    public boolean isSample() {
        return sample;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public String getSeedKey() {
        return seedKey;
    }
}
