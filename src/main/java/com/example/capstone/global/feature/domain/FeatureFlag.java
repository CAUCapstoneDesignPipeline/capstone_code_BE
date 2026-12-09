package com.example.capstone.global.feature.domain;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 기능 플래그 하나. 기존 플래그는 모든 사용자에게 같은 값이다. analogy, reminder, connections_home, folder_link, login_tutorial,
 * in_note_find, convert_handwriting, link_cards만 audience로 켜졌을 때의 범위(개발자 계정만·전체)를 정하며, 그 밖의 플래그는 audience가 늘 all이다.
 */
@Entity
@Table(name = "feature_flag")
public class FeatureFlag {
    public static final String GRAPH_V2 = "graph_v2";
    public static final String GRAPH_V2_STARFIELD = "graph_v2_starfield";
    public static final String GRAPH_V2_SAND = "graph_v2_sand";
    public static final String ANALOGY = "analogy";
    public static final String REMINDER = "reminder";
    /** "찾은 연결" 첫 화면과 예시 노트, 노트별 카드 장수(#213) */
    public static final String CONNECTIONS_HOME = "connections_home";
    /** 폴더 연결(#213) */
    public static final String FOLDER_LINK = "folder_link";
    /** 로그인 튜토리얼(#235) */
    public static final String LOGIN_TUTORIAL = "login_tutorial";
    /** 노트 안에서 찾기(#238) */
    public static final String IN_NOTE_FIND = "in_note_find";
    /** 필기 변환(#238) */
    public static final String CONVERT_HANDWRITING = "convert_handwriting";
    /** 연결형 카드(docs #92) */
    public static final String LINK_CARDS = "link_cards";
    public static final String AUDIENCE_ALL = "all";
    public static final String AUDIENCE_DEVELOPERS = "developers";

    @Id
    @Column(name = "key", columnDefinition = "text")
    private String key;
    @Column(nullable = false)
    private boolean enabled;
    @Column(nullable = false, columnDefinition = "text")
    private String audience;
    @Column(name = "updated_by")
    private UUID updatedBy;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected FeatureFlag() {
    }

    /** audience로 범위를 정하는 플래그인지. 지금은 analogy, reminder, connections_home, folder_link, login_tutorial,
     * in_note_find, convert_handwriting, link_cards다. */
    public static boolean scoped(String key) {
        return ANALOGY.equals(key) || REMINDER.equals(key) || CONNECTIONS_HOME.equals(key) || FOLDER_LINK.equals(key)
                || LOGIN_TUTORIAL.equals(key) || IN_NOTE_FIND.equals(key) || CONVERT_HANDWRITING.equals(key)
                || LINK_CARDS.equals(key);
    }

    /**
     * 같은 값으로 바꿔도 바꾼 계정과 시각은 새로 기록한다. 범위를 정하는 플래그는 audience가 null이면 저장된 값을 두고,
     * 끌 때는 요청과 상관없이 developers로 되돌린다. 그 밖의 플래그는 audience를 바꾸지 않는다.
     */
    public void change(boolean enabled, String audience, UUID by, Instant at) {
        this.enabled = enabled;
        if (scoped(key)) {
            if (!enabled) {
                this.audience = AUDIENCE_DEVELOPERS;
            } else if (audience != null) {
                this.audience = audience;
            }
        }
        this.updatedBy = by;
        this.updatedAt = at;
    }

    public String getKey() { return key; }
    public boolean isEnabled() { return enabled; }
    public String getAudience() { return audience; }
    public UUID getUpdatedBy() { return updatedBy; }
    public Instant getUpdatedAt() { return updatedAt; }
}
