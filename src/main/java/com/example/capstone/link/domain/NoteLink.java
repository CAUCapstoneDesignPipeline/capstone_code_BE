package com.example.capstone.link.domain;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 연결 하나(#216). 사용자가 고른 바깥 폴더에 대응하지만 폴더의 위치는 저장하지 않는다(서버가 모른다).
 * syncId는 진행 중인 동기화 하나다. 다시 시작하면 바뀌고 syncSeq가 1 오른다. 끝내면 syncId를 비우고 lastSyncedAt을 적는다.
 */
@Entity
@Table(name = "note_link")
public class NoteLink {
    public static final String KIND_FOLDER = "folder";
    @Id private UUID id;
    @Column(name = "user_id", nullable = false) private UUID userId;
    @Column(nullable = false, columnDefinition = "text") private String kind;
    @Column(nullable = false, columnDefinition = "text") private String name;
    @Column(name = "sync_id") private UUID syncId;
    @Column(name = "sync_seq", nullable = false) private int syncSeq;
    @Column(name = "sync_started_at") private Instant syncStartedAt;
    @Column(name = "last_synced_at") private Instant lastSyncedAt;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
    protected NoteLink() { }
    public NoteLink(UUID userId, String name, Instant now) {
        this.id = UUID.randomUUID(); this.userId = userId; this.kind = KIND_FOLDER; this.name = name; this.createdAt = now;
    }
    /** 새 동기화를 시작한다. 진행 중이던 것은 이 순간부터 409다. */
    public void startSync(UUID sync, Instant now) { this.syncId = sync; this.syncSeq++; this.syncStartedAt = now; }
    /** 진행 중인 동기화를 끝낸다. */
    public void finishSync(Instant now) { this.syncId = null; this.syncStartedAt = null; this.lastSyncedAt = now; }
    public boolean syncing(UUID sync) { return syncId != null && syncId.equals(sync); }
    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public String getKind() { return kind; }
    public String getName() { return name; }
    public UUID getSyncId() { return syncId; }
    public int getSyncSeq() { return syncSeq; }
    public Instant getSyncStartedAt() { return syncStartedAt; }
    public Instant getLastSyncedAt() { return lastSyncedAt; }
    public Instant getCreatedAt() { return createdAt; }
}
