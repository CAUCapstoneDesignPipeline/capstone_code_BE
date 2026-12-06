package com.example.capstone.note.domain;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.DynamicUpdate;

@Entity
@Table(name = "note")
@DynamicUpdate
public class Note {
    public static final String SOURCE_MANUAL = "manual";
    public static final String SOURCE_FOLDER = "folder";
    @Id private UUID id;
    @Column(name = "user_id", nullable = false) private UUID userId;
    @Column(name = "topic_id") private UUID topicId;
    @Column(nullable = false, columnDefinition = "text") private String title;
    @Column(nullable = false, columnDefinition = "text") private String body;
    @Version @Column(nullable = false) private int version;
    @Column(name = "input_revision", nullable = false) private long inputRevision;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    /** 출처. manual(직접 쓴 노트) 또는 folder(연결한 폴더에서 온 노트, 읽기 전용)다(#213) */
    @Column(nullable = false, columnDefinition = "text") private String source = SOURCE_MANUAL;
    /** 이 노트가 온 연결. 연결을 끊고 남긴 노트와 직접 쓴 노트는 null이다 */
    @Column(name = "link_id") private UUID linkId;
    /** 연결한 폴더를 기준으로 한 상대 경로. folder 노트에만 있다 */
    @Column(name = "external_path", columnDefinition = "text") private String externalPath;
    @Column(name = "external_sha256", columnDefinition = "text") private String externalSha256;
    @Column(name = "external_modified_at") private Instant externalModifiedAt;
    @Column(name = "external_seen_seq") private Integer externalSeenSeq;
    @Column(name = "external_missing", nullable = false) private boolean externalMissing;
    /** 예시 노트 넣기로 들어온 노트의 묶음 이름. 없으면 null */
    @Column(name = "example_set", columnDefinition = "text") private String exampleSet;
    protected Note() { }
    public Note(UUID userId,UUID topicId,String title,String body,Instant now) {
        this.id=UUID.randomUUID(); this.userId=userId; this.topicId=topicId; this.title=title;
        this.body=body; this.createdAt=now; this.updatedAt=now;
    }
    public void edit(String title,String body,Instant now) {
        this.title=title; this.body=body;
        // Even a same-content save is a versioned operation.
        this.updatedAt=now.isAfter(updatedAt)?now:updatedAt.plusNanos(1000);
    }
    /** 예시 노트 넣기로 들어온 노트에 묶음 이름을 붙인다. 노트를 고쳐도 지워지지 않는다. */
    public void markExample(String set) { this.exampleSet=set; }
    public long getInputRevision() { return inputRevision; }
    public UUID getUserId() { return userId; }
    public UUID getId() { return id; }
    public UUID getTopicId() { return topicId; }
    public String getTitle() { return title; }
    public String getBody() { return body; }
    public int getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public String getSource() { return source; }
    public UUID getLinkId() { return linkId; }
    public String getExternalPath() { return externalPath; }
    public String getExternalSha256() { return externalSha256; }
    public Instant getExternalModifiedAt() { return externalModifiedAt; }
    public Integer getExternalSeenSeq() { return externalSeenSeq; }
    public boolean isExternalMissing() { return externalMissing; }
    public String getExampleSet() { return exampleSet; }
}
