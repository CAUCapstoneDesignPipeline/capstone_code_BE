package com.example.capstone.global.feature.domain;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 모든 사용자에게 같은 값으로 적용되는 기능 플래그 하나. */
@Entity
@Table(name = "feature_flag")
public class FeatureFlag {
    public static final String GRAPH_V2 = "graph_v2";
    public static final String GRAPH_V2_STARFIELD = "graph_v2_starfield";
    public static final String GRAPH_V2_SAND = "graph_v2_sand";

    @Id
    @Column(name = "key", columnDefinition = "text")
    private String key;
    @Column(nullable = false)
    private boolean enabled;
    @Column(name = "updated_by")
    private UUID updatedBy;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected FeatureFlag() {
    }

    /** 같은 값으로 바꿔도 바꾼 계정과 시각은 새로 기록한다. */
    public void change(boolean enabled, UUID by, Instant at) {
        this.enabled = enabled;
        this.updatedBy = by;
        this.updatedAt = at;
    }

    public String getKey() { return key; }
    public boolean isEnabled() { return enabled; }
    public UUID getUpdatedBy() { return updatedBy; }
    public Instant getUpdatedAt() { return updatedAt; }
}
