package com.example.capstone.reminder.domain;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

/** 사용자가 그만 보기로 한 키워드. 사용자 단위이고 노트와 무관하다. 행은 {@code ReminderDismissalRepository}의 쿼리로만 넣는다. */
@Entity
@Table(name = "reminder_dismissal")
@IdClass(ReminderDismissal.Key.class)
public class ReminderDismissal {
    @Id
    @Column(name = "user_id")
    private UUID userId;
    @Id
    @Column(name = "keyword_key", columnDefinition = "text")
    private String keywordKey;
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    protected ReminderDismissal() {
    }

    public UUID getUserId() {
        return userId;
    }

    public String getKeywordKey() {
        return keywordKey;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public record Key(UUID userId, String keywordKey) implements Serializable {
    }
}
