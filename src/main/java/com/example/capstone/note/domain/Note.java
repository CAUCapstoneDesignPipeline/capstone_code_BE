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
    /**
     * 연결한 폴더의 파일 하나로 만든 노트(#216). 출처는 folder이고 이 앱에서는 읽기 전용이다.
     * seq는 이 노트를 본 동기화의 번호(note_link.sync_seq)이며 끝낼 때 사라짐 표시를 가르는 데 쓴다.
     */
    public static Note linked(UUID userId,UUID topicId,String title,String body,UUID linkId,String path,String sha256,Instant modifiedAt,int seq,Instant now) {
        Note note=new Note(userId,topicId,title,body,now);
        note.source=SOURCE_FOLDER; note.linkId=linkId; note.externalPath=path; note.externalSha256=sha256;
        note.externalModifiedAt=modifiedAt; note.externalSeenSeq=seq; note.externalMissing=false;
        return note;
    }
    /** 동기화로 바깥 파일의 바뀐 본문을 받는다. 제목과 주제는 그대로이고 version은 1 오른다. */
    public void syncBody(String body,String sha256,Instant modifiedAt,int seq,Instant now) {
        this.body=body; this.externalSha256=sha256; this.externalModifiedAt=modifiedAt; this.externalSeenSeq=seq; this.externalMissing=false;
        this.updatedAt=now.isAfter(updatedAt)?now:updatedAt.plusNanos(1000);
    }
    /** 연결된 노트(출처 folder)는 이 앱에서 제목·본문을 고치거나 주제를 옮길 수 없다. 연결을 끊고 남긴 노트도 같다. */
    public boolean isReadOnly() { return SOURCE_FOLDER.equals(source); }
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
