package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/** 분석 결과를 추천 카드로 투영한다. 카드의 한쪽 근거는 항상 작업을 요청한 노트다. */
@Repository
public class RecommendationRepository {
    /** 한 작업이 돌려주는 추천 수 상한. 외부 지식도 이 카드에만 부른다. */
    public static final int CARD_LIMIT=5;
    private static final String JOB="""
        select jsonb_build_object('id',j.id,'noteId',j.note_id,'status',j.status,'lifecycleState',j.lifecycle_state,'createdAt',j.created_at,'finishedAt',j.finished_at)::text
        from analysis_job j
        """;
    private static final String EVIDENCE="""
        (select jsonb_build_object('noteId',s.original_note_id,'noteTitle',coalesce(n.title,s.title),'noteVersion',s.note_version,
          'startOffset',e.start_offset,'endOffset',e.end_offset,'quote',e.quote)
         from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
          left join note n on n.id=s.note_id and n.user_id=s.user_id
         where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise') and %s
         order by s.original_note_id,e.start_offset,e.end_offset,e.id limit 1)
        """;
    private static final String ELIGIBLE="r.derivation_status='conclusion' and r.soundness='sound' and coalesce(r.detail->>'hypothesis','false')='false' and r.review_status<>'rejected'";
    private final AnalysisStore db;
    public RecommendationRepository(AnalysisStore db) { this.db=db; }
    public JsonNode job(UUID user,UUID job) { return db.one(JOB+" where j.id=:job and j.user_id=:user",Map.of("user",user,"job",job)); }
    /** 같은 노트에서 이 작업 뒤에 만들어진 가장 새 작업. 대체된 작업의 조회는 이 작업을 따른다. */
    public JsonNode newestAfter(UUID user,UUID job) {
        return db.one(JOB+"""
           join analysis_job base on base.id=:job and base.user_id=:user and base.note_id=j.note_id
          where j.user_id=:user and (j.created_at,j.id)>(base.created_at,base.id) order by j.created_at desc,j.id desc limit 1
          """,Map.of("user",user,"job",job));
    }
    /**
     * 작업이 낸 추천 후보마다 같은 지문(recommendation_id)의 가장 새 결과를 카드로 보여 준다.
     * 최종 답(이해함·알고 있던 내용)을 받은 지문은 다시 추천하지 않는다.
     */
    public List<JsonNode> cards(UUID user,UUID job,UUID note,int limit) {
        return db.rows("with candidates as(select distinct r.recommendation_id from analysis_result r where r.user_id=:user and r.job_id=:job and "+ELIGIBLE+"""
           and exists(select 1 from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
            where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise') and s.original_note_id=:note)
           and exists(select 1 from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
            where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise') and s.original_note_id<>:note)),
          latest as(select distinct on(r.recommendation_id) r.* from analysis_result r join candidates c on c.recommendation_id=r.recommendation_id
           where r.user_id=:user"""+" and "+ELIGIBLE+" order by r.recommendation_id,r.created_at desc,r.id desc)"+"""
          select jsonb_build_object('id',r.recommendation_id,'resultId',r.id,'revision',r.recommendation_revision,'freshness',r.freshness,'conclusion',r.conclusion,'evidenceA',"""+EVIDENCE.formatted("s.original_note_id=:note")
                +",'evidenceB',"+EVIDENCE.formatted("s.original_note_id<>:note")+"""
          ,'relatedKeywords',coalesce((select jsonb_agg(c.value->>'label' order by c.ordinality) from jsonb_array_elements(case when jsonb_typeof(r.detail->'path'->'concepts')='array' then r.detail->'path'->'concepts' else '[]'::jsonb end) with ordinality c),'[]'::jsonb)
          ,'externalKnowledge',(select jsonb_build_object('summary',k.summary,'sourceUrl',k.source_url) from recommendation_external_knowledge k
            where k.user_id=r.user_id and k.result_id=r.id and k.status='found'))::text
          from latest r
          where not exists(select 1 from recommendation_feedback f join analysis_result answered on answered.id=f.result_id and answered.user_id=f.user_id
            where f.user_id=r.user_id and answered.recommendation_id=r.recommendation_id and f.action in ('understood','known'))
          order by r.created_at,r.id limit :limit
          """,Map.of("user",user,"job",job,"note",note,"limit",limit));
    }
    /** 추천 id(지문)의 가장 새 결과를 잠근다. 피드백은 이 결과에 기록한다. */
    public JsonNode lockResult(UUID user,UUID id) {
        return db.one("select to_jsonb(r)::text from analysis_result r where r.user_id=:user and r.recommendation_id=:id and "+ELIGIBLE+" order by r.created_at desc,r.id desc limit 1 for update",Map.of("user",user,"id",id));
    }
    /** 챗봇 배경 자료: 추천 id의 가장 새 결과, 요청 노트, 경로 개념 이름, 노트별 대표 근거 문장. */
    public JsonNode chatCard(UUID user,UUID id) {
        return db.one("""
          select jsonb_build_object('conclusion',r.conclusion,'requestedNoteId',j.note_id,
           'keywords',coalesce((select jsonb_agg(c.value->>'label' order by c.ordinality) from jsonb_array_elements(case when jsonb_typeof(r.detail->'path'->'concepts')='array' then r.detail->'path'->'concepts' else '[]'::jsonb end) with ordinality c),'[]'::jsonb),
           'evidence',coalesce((select jsonb_agg(x.v order by x.requested desc,x.note) from(
             select distinct on(s.original_note_id) s.original_note_id note,s.original_note_id=j.note_id requested,
              jsonb_build_object('noteId',s.original_note_id,'noteTitle',coalesce(n.title,s.title),'quote',e.quote) v
             from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
              left join note n on n.id=s.note_id and n.user_id=s.user_id
             where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise')
             order by s.original_note_id,e.start_offset,e.end_offset,e.id) x),'[]'::jsonb))::text
          from analysis_result r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id
          where r.user_id=:user and r.recommendation_id=:id"""+" and "+ELIGIBLE+" order by r.created_at desc,r.id desc limit 1",Map.of("user",user,"id",id));
    }
    /** 이해함·알고 있던 내용은 최종 답이다. 이해가 안 됨은 뒤에 최종 답을 받을 수 있다. */
    public String finalAnswer(UUID user,UUID recommendation) {
        JsonNode row=db.one("""
          select to_jsonb(f.action)::text from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
          where f.user_id=:user and r.recommendation_id=:recommendation and f.action in ('understood','known') order by f.created_at,f.id limit 1
          """,Map.of("user",user,"recommendation",recommendation));
        return row==null?null:row.asString();
    }
    /**
     * "이해 안 됨" 키워드(#156): 가장 최근 답이 confused인 추천마다 가장 새 결과의 경로 개념(카드의 relatedKeywords)을 준다.
     * 뒤이어 이해함·알고 있던 내용으로 답했거나 가장 새 결과의 근거가 사라진(evidence_lost) 추천은 뺀다.
     */
    public List<JsonNode> confusedKeywords(UUID user) {
        return db.rows("""
          with answered as(select distinct on(r.recommendation_id) r.recommendation_id,f.action
            from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
           where f.user_id=:user order by r.recommendation_id,f.created_at desc,f.id desc),
          latest as(select distinct on(r.recommendation_id) r.* from analysis_result r join answered a on a.recommendation_id=r.recommendation_id
           where r.user_id=:user and a.action='confused'"""+" and "+ELIGIBLE+" order by r.recommendation_id,r.created_at desc,r.id desc)"+"""
          select jsonb_build_object('conceptId',c.value->>'conceptId','label',c.value->>'label')::text
           from latest r cross join jsonb_array_elements(case when jsonb_typeof(r.detail->'path'->'concepts')='array' then r.detail->'path'->'concepts' else '[]'::jsonb end) c
          where r.freshness<>'evidence_lost'
          """,Map.of("user",user));
    }
    /**
     * 전체 그래프 v2(설계서 6장): 사용자가 답한 추천마다 행 하나.
     * <ul>
     *   <li>답(action)은 최종 답(이해함·알고 있던 내용)이 있으면 그것({@link #finalAnswer}와 같이 처음 것), 없으면 가장 최근 답이다.
     *       answeredAt은 그 답의 시각이다.</li>
     *   <li>known은 id와 action만 준다. 알고 있던 내용으로 답하면 그 결과가 거절 검토(review_status=rejected)되어 자격 조건에서
     *       빠지므로, 가장 새 결과를 찾지 않고 답만으로 센다.</li>
     *   <li>understood·confused는 같은 지문의 가장 새 결과(카드와 같은 자격 조건)를 하나 붙인다. 자격 있는 결과가 없으면 행이 없다.
     *       근거 a는 그 결과를 낸 작업이 요청한 노트, b는 다른 노트이며 고르는 방식은 카드와 같다. 근거 노트의 지금 주제(aTopicId·bTopicId,
     *       미분류나 지워진 노트는 null)를 함께 준다.</li>
     * </ul>
     * 모든 조인은 같은 user_id로 묶는다. 순서는 정하지 않는다(서비스가 센 뒤 정렬하고 자른다).
     */
    public List<JsonNode> bridges(UUID user) {
        return db.rows("""
          with answered as(select distinct on(r.recommendation_id) r.recommendation_id,f.action,f.created_at answered_at
            from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
           where f.user_id=:user
           order by r.recommendation_id,(f.action in ('understood','known')) desc,
            case when f.action in ('understood','known') then f.created_at end,case when f.action in ('understood','known') then f.id end,
            f.created_at desc,f.id desc),
          latest as(select distinct on(r.recommendation_id) r.*,a.action,a.answered_at from analysis_result r join answered a on a.recommendation_id=r.recommendation_id
           where r.user_id=:user and a.action in ('understood','confused')"""+" and "+ELIGIBLE+"""
           order by r.recommendation_id,r.created_at desc,r.id desc)
          select jsonb_build_object('id',a.recommendation_id,'action',a.action)::text from answered a where a.action='known'
          union all
          select jsonb_build_object('id',r.recommendation_id,'action',r.action,'answeredAt',r.answered_at,'revision',r.recommendation_revision,
            'freshness',r.freshness,'conclusion',r.conclusion
            ,'relatedKeywords',coalesce((select jsonb_agg(c.value->>'label' order by c.ordinality) from jsonb_array_elements(case when jsonb_typeof(r.detail->'path'->'concepts')='array' then r.detail->'path'->'concepts' else '[]'::jsonb end) with ordinality c),'[]'::jsonb)
            ,'a',ea.v,'aTopicId',(select n.topic_id from note n where n.user_id=r.user_id and n.id=(ea.v->>'noteId')::uuid)
            ,'b',eb.v,'bTopicId',(select n.topic_id from note n where n.user_id=r.user_id and n.id=(eb.v->>'noteId')::uuid)
            ,'externalKnowledge',(select jsonb_build_object('summary',k.summary,'sourceUrl',k.source_url) from recommendation_external_knowledge k
              where k.user_id=r.user_id and k.result_id=r.id and k.status='found'))::text
          from latest r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id
          """+" cross join lateral(select "+EVIDENCE.formatted("s.original_note_id=j.note_id")+" v) ea"
            +" cross join lateral(select "+EVIDENCE.formatted("s.original_note_id<>j.note_id")+" v) eb",Map.of("user",user));
    }
    public void feedback(UUID user,UUID result,String action) {
        db.write("insert into recommendation_feedback(id,user_id,result_id,action) values(:id,:user,:result,:action)",Map.of("id",UUID.randomUUID(),"user",user,"result",result,"action",action));
    }
}
