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
    @Column(name = "created_at", nullable = false) private Instant createdAt;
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
    public UUID getId() { return id; }
    public UUID getParentId() { return parentId; }
    public String getName() { return name; }
    public int getSortOrder() { return sortOrder; }
    public Integer getColorSlot() { return colorSlot==null?null:colorSlot.intValue(); }
    public Instant getCreatedAt() { return createdAt; }
}
