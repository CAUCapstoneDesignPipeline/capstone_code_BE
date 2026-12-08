package com.example.capstone.topic.domain;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "topic")
public class Topic {
    @Id private UUID id;
    @Column(name = "user_id", nullable = false) private UUID userId;
    @Column(name = "parent_id") private UUID parentId;
    @Column(nullable = false, columnDefinition = "text") private String name;
    @Column(name = "sort_order", nullable = false) private int sortOrder;
    /** 색 칸 번호 1~24. 최상위 주제만 값을 가진다(#204) */
    @Column(name = "color_slot") private Short colorSlot;
    /** 수강 학기. 둘은 함께 있거나 함께 없고 최상위 주제만 값을 가진다(#210). term은 first, summer, second, winter */
    @Column(name = "term_year") private Short termYear;
    @Column(name = "term", columnDefinition = "text") private String term;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
    /** 예시 노트 넣기가 만든 주제의 표시(#213). API 응답에는 없다 */
    @Column(name = "example_set", columnDefinition = "text") private String exampleSet;
    protected Topic() { }
    public Topic(UUID userId,String name,int sortOrder,Instant now) { this(userId,null,name,sortOrder,now); }
    public Topic(UUID userId,UUID parentId,String name,int sortOrder,Instant now) {
        this.id=UUID.randomUUID(); this.userId=userId; this.parentId=parentId; this.name=name; this.sortOrder=sortOrder; this.createdAt=now;
    }
    public void moveTo(UUID parentId,int order) { this.parentId=parentId; this.sortOrder=order; }
    public void reorder(int order) { this.sortOrder=order; }
    public void rename(String name) { this.name=name; }
    /** 색 칸을 정한다. null이면 비운다(하위 주제가 되었거나 빈 칸이 없음) */
    public void paint(Integer slot) { this.colorSlot=slot==null?null:slot.shortValue(); }
    /** 수강 학기를 정한다. 값 검사는 서비스가 한다 */
    public void takeTerm(int year,String term) { this.termYear=(short)year; this.term=term; }
    /** 수강 학기를 비운다 */
    public void clearTerm() { this.termYear=null; this.term=null; }
    public UUID getId() { return id; }
    public UUID getParentId() { return parentId; }
    public String getName() { return name; }
    public int getSortOrder() { return sortOrder; }
    public Integer getColorSlot() { return colorSlot==null?null:colorSlot.intValue(); }
    public Integer getTermYear() { return termYear==null?null:termYear.intValue(); }
    public String getTerm() { return term; }
    public Instant getCreatedAt() { return createdAt; }
    /** 예시 노트 넣기가 만든 주제라는 표시. 지울 때 비었으면 함께 지운다. */
    public void markExample(String set) { this.exampleSet=set; }
    public String getExampleSet() { return exampleSet; }
}
