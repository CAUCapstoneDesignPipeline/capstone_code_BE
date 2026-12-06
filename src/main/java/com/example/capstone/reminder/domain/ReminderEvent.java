package com.example.capstone.reminder.domain;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 표시를 눌러 연 것(opened)과 예전 노트로 간 것(navigated)의 기록. 사용 여부를 보는 용도라 읽는 응답은 없다. */
@Entity
@Table(name = "reminder_event")
public class ReminderEvent {
    public static final String OPENED = "opened";
    public static final String NAVIGATED = "navigated";

    @Id
    private UUID id;
    @Column(name = "user_id", nullable = false)
    private UUID userId;
    @Column(name = "note_id", nullable = false)
    private UUID noteId;
    @Column(name = "source_note_id", nullable = false)
    private UUID sourceNoteId;
    @Column(name = "keyword_key", nullable = false, columnDefinition = "text")
    private String keywordKey;
    @Column(nullable = false, columnDefinition = "text")
    private String type;
    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    protected ReminderEvent() {
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getNoteId() {
        return noteId;
    }

    public UUID getSourceNoteId() {
        return sourceNoteId;
    }

    public String getKeywordKey() {
        return keywordKey;
    }

    public String getType() {
        return type;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
