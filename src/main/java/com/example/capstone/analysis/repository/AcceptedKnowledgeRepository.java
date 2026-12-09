package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/** "이해함"으로 받아들인 지식(#142). 따로 저장하지 않고 추천 결과·피드백·근거·외부 지식에서 읽는다. */
@Repository
public class AcceptedKnowledgeRepository {
    private final AnalysisStore db;
    public AcceptedKnowledgeRepository(AnalysisStore db) { this.db=db; }

    /**
     * 추천마다 가장 최근 답이 understood인 것만, 그 답을 받은 결과의 결론·근거 구간·경로 키워드·외부 지식을 준다.
     * 근거 노트가 notes 밖에 있는 지식은 빼고, 근거 노트가 삭제된 지식도 뺀다. 오래 받아들인 것부터 최대 limit개다.
     * 비슷한 개념 추천(kind=analogy)의 답은 개수 상한을 세기 전에 뺀다(답을 고르는 CTE 안에서 거른다). 밖에서 거르면 그 답이 limit개 자리를 차지한다.
     */
    public List<JsonNode> forNotes(UUID user,List<UUID> notes,int limit) {
        if(notes.isEmpty()) return List.of();
        return db.rows("""
          with answered as(select distinct on(r.recommendation_id) r.recommendation_id,f.action,f.result_id,f.created_at
            from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
           where f.user_id=:user and r.kind not in ('analogy','link') order by r.recommendation_id,f.created_at desc,f.id desc)
          select jsonb_build_object('id',a.recommendation_id,'conclusion',r.conclusion,
           'labels',coalesce((select jsonb_agg(c.value->>'label' order by c.ordinality) from jsonb_array_elements(
             case when jsonb_typeof(r.detail->'path'->'concepts')='array' then r.detail->'path'->'concepts' else '[]'::jsonb end) with ordinality c),'[]'::jsonb),
           'sources',coalesce((select jsonb_agg(distinct jsonb_build_object('noteId',s.original_note_id,'startOffset',e.start_offset,'endOffset',e.end_offset,'quote',e.quote))
             from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id where e.result_id=r.id and e.user_id=r.user_id),'[]'::jsonb),
           'external',coalesce((select jsonb_agg(jsonb_build_object('url',k.source_url,'summary',k.summary)) from recommendation_external_knowledge k
             where k.user_id=r.user_id and k.result_id=r.id and k.status='found'),'[]'::jsonb))::text
          from answered a join analysis_result r on r.id=a.result_id and r.user_id=:user
          where a.action='understood'
           and not exists(select 1 from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
            where e.result_id=r.id and e.user_id=r.user_id and (s.note_id is null or s.original_note_id not in (:notes)))
          order by a.created_at,a.recommendation_id limit :limit
          """,Map.of("user",user,"notes",notes,"limit",limit));
    }
}
