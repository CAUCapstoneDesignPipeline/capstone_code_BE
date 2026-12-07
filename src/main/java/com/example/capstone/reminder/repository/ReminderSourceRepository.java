package com.example.capstone.reminder.repository;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 전에 배운 내용 알림이 읽는 노트 기록. 모든 조회는 한 사용자의 노트·주제·분석 결과로 한정하고(모든 표에 user_id 조건),
 * 지워진 노트(note 행이 없는 노트)는 읽지 않는다.
 * <p>
 * 노트마다 쓰는 분석은 AnalysisGraphRepository.topicKeywords·pageKeywords와 같은 방식으로 고른다: 그 노트를 담은 성공한 작업 가운데
 * 가장 최근 것(작업의 created_at, id 내림차순)의 snapshot이고, 개념 항목이 하나도 없는 snapshot은 건너뛴다. 키워드는 그 snapshot의
 * 개념 항목(analysis_graph_item, kind=concept)이다. 추천 지식에서 올라온 항목(origin=generated)과 언급 위치가 없는 항목은 쓰지 않는다.
 * 그 두 조회와 달리 구버전 개념 언급(concept_mention)은 합치지 않는다. 그 행에는 분석 snapshot(본문과 version)이 없어 표시 위치와 예전 문장의
 * 기준 본문을 정할 수 없다.
 * 주제는 노트가 속한 주제의 최상위 주제(topic.parent_id를 따라 올라간 주제, 재귀 CTE)이고 미분류는 null이다. PostgreSQL 전용 SQL이다.
 * 최상위 주제의 수강 학기(docs #61)는 같은 CTE의 root_term_year(smallint)와 root_term(first·summer·second·winter, 적지 않았으면 둘 다 null)이다.
 * CTE는 이 사용자의 주제만 따라 올라가므로 다른 사용자의 주제 이름과 학기는 읽지 않는다.
 */
@Repository
public class ReminderSourceRepository {
    private static final String ROOTS = """
            with recursive roots(id,root_id,root_name,root_term_year,root_term) as(
             select t.id,t.id,t.name,t.term_year,t.term from topic t where t.user_id=:user and t.parent_id is null
             union select c.id,r.root_id,r.root_name,r.root_term_year,r.root_term from topic c join roots r on c.parent_id=r.id where c.user_id=:user),
            """;
    /**
     * 앞의 %s는 더 읽을 snapshot 열, 뒤의 %s는 더할 조건이다. 개념 항목의 job_id는 외래 키로 snapshot의 job_id와 같으므로 exists의 job_id 조건은
     * 결과를 바꾸지 않고, 개념 항목의 (job_id, snapshot_id, kind, external_ref) 색인을 타게 한다(없으면 다른 사용자 행까지 표 전체를 읽는다).
     */
    private static final String LATEST = """
            latest as(
             select distinct on(s.original_note_id) s.original_note_id note_id,s.id snapshot_id,s.job_id%s
             from analysis_snapshot s join analysis_job j on j.id=s.job_id and j.user_id=s.user_id
             where s.user_id=:user and j.status='succeeded' %s
              and exists(select 1 from analysis_graph_item g where g.job_id=s.job_id and g.snapshot_id=s.id and g.user_id=s.user_id and g.kind='concept')
             order by s.original_note_id,j.created_at desc,j.id desc)
            """;
    /** 쓰는 개념 항목: l(latest)의 snapshot, 추천 지식이 아님, 이름이 문자열, 언급 위치가 하나 이상. */
    private static final String USABLE = """
            from analysis_graph_item g where g.snapshot_id=l.snapshot_id and g.job_id=l.job_id and g.user_id=:user and g.kind='concept'
             and (g.value->>'origin') is distinct from 'generated' and jsonb_typeof(g.value->'label')='string'
             and jsonb_typeof(g.value->'mentions')='array' and jsonb_array_length(g.value->'mentions')>0
            """;
    private static final String KEYWORDS = ROOTS + LATEST.formatted("", "") + """
            select jsonb_build_object('noteId',n.id,'topicId',r.root_id,'created',floor(extract(epoch from n.created_at))::bigint,
             'termYear',r.root_term_year,'term',r.root_term,
             'labels',coalesce((select jsonb_agg(g.value->>'label' order by g.id) %s),'[]'::jsonb))::text
            from latest l join note n on n.id=l.note_id and n.user_id=:user left join roots r on r.id=n.topic_id
            order by n.id
            """.formatted(USABLE);
    private static final String NOTES = ROOTS + LATEST.formatted(",s.note_version,s.title,s.body", "and s.original_note_id in (:notes)") + """
            select jsonb_build_object('noteId',n.id,'noteVersion',l.note_version,'snapshotTitle',l.title,'snapshotBody',l.body,
             'title',n.title,'body',n.body,'topicId',r.root_id,'topicName',r.root_name,
             'concepts',coalesce((select jsonb_agg(jsonb_build_object('label',g.value->'label','mentions',g.value->'mentions') order by g.id) %s),'[]'::jsonb))::text
            from latest l join note n on n.id=l.note_id and n.user_id=:user left join roots r on r.id=n.topic_id
            order by n.id
            """.formatted(USABLE);

    /** 고른 노트마다 쓰는 분석 snapshot의 id와 지금 본문의 SHA-256(판정 저장 직전의 확인). 본문은 읽지만 개념 항목과 주제는 읽지 않는다. */
    private static final String STATES = "with " + LATEST.formatted("", "and s.original_note_id in (:notes)") + """
            select jsonb_build_object('noteId',n.id,'snapshotId',l.snapshot_id,'bodySha',encode(sha256(convert_to(n.body,'UTF8')),'hex'))::text
            from latest l join note n on n.id=l.note_id and n.user_id=:user
            order by n.id
            """;

    private final EntityManager entityManager;
    private final ObjectMapper mapper;

    public ReminderSourceRepository(EntityManager entityManager, ObjectMapper mapper) {
        this.entityManager = entityManager;
        this.mapper = mapper;
    }

    /**
     * 분석된 모든 노트의 키워드 이름(본문은 읽지 않는다). 노트마다 한 행이고 노트 id 순이다:
     * {noteId, topicId(최상위 주제, 미분류는 null), created(note.created_at의 epoch 초), termYear·term(최상위 주제의 수강 학기, 적지 않았거나 미분류면 null),
     * labels[개념 항목 id 순]}.
     * 쓸 개념이 없는 노트도 행은 있다(전체 노트 수에 든다).
     */
    public List<JsonNode> keywords(UUID user) {
        return rows(KEYWORDS, Map.of("user", user));
    }

    /**
     * 고른 노트의 분석 snapshot과 지금 노트 행. 노트마다 한 행이다:
     * {noteId, noteVersion, snapshotTitle, snapshotBody, title, body(지금 본문), topicId, topicName, concepts[{label, mentions[{surface, startOffset, endOffset}]}]}.
     */
    public List<JsonNode> notes(UUID user, Collection<UUID> notes) {
        if (notes.isEmpty()) {
            return List.of();
        }
        return rows(NOTES, Map.of("user", user, "notes", notes));
    }

    /**
     * 고른 노트의 상태: 노트 id 문자열 → "쓰는 분석 snapshot id:지금 본문의 SHA-256". 지워졌거나 쓸 분석이 없는 노트는 빠진다.
     * 판정 쌍의 두 문장은 이 두 값(분석 snapshot과, 예전 문장이 남아 있는지 보는 지금 본문)에서만 나오므로 상태가 같으면 쌍의 해시도 같다.
     */
    public Map<String, String> states(UUID user, Collection<UUID> notes) {
        Map<String, String> out = new java.util.HashMap<>();
        if (notes.isEmpty()) {
            return out;
        }
        for (JsonNode row : rows(STATES, Map.of("user", user, "notes", notes))) {
            out.put(row.path("noteId").asString(), row.path("snapshotId").asString() + ":" + row.path("bodySha").asString());
        }
        return out;
    }

    private List<JsonNode> rows(String sql, Map<String, ?> parameters) {
        Query query = entityManager.createNativeQuery(sql);
        parameters.forEach(query::setParameter);
        return ((List<?>) query.getResultList()).stream().map(value -> mapper.readTree(value.toString())).toList();
    }
}
