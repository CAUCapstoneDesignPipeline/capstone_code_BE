package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 추천은 지문(recommendation_id) 하나다. 분석 작업은 그 관계를 관찰한 기록이고, 추천의 내용은 같은 지문의 가장 새 결과(자격 조건을 만족하는 것)다.
 * 추천을 보일지와 답할 수 있는지는 작업이 아니라 근거 문장이 지금 노트 본문에 그대로 있는지({@link #INTACT})로 정한다.
 */
@Repository
public class RecommendationRepository {
    /** 한 작업이 돌려주는 추천 수 상한. 외부 지식도 이 카드에만 부른다. */
    public static final int CARD_LIMIT=5;
    /** 답할 수 있는 추천 목록의 상한. */
    public static final int OPEN_LIMIT=500;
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
    /**
     * 결과 r이 인용한 근거 문장이 모두 지금 노트 본문에 글자 그대로 있는지. 근거 노트가 지워졌으면 false다.
     * 저장된 freshness와 달리 매번 지금 본문과 대조하므로, 지운 문장을 되돌리면 다시 true가 된다.
     */
    private static final String INTACT="""
        (exists(select 1 from analysis_result_evidence e where e.result_id=r.id and e.user_id=r.user_id)
         and not exists(select 1 from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
           left join note n on n.id=s.original_note_id and n.user_id=s.user_id
          where e.result_id=r.id and e.user_id=r.user_id and (n.id is null or strpos(n.body,e.quote)=0)))
        """;
    /** 지문마다 가장 새 결과. */
    private static final String LATEST="latest as(select distinct on(r.recommendation_id) r.* from analysis_result r where r.user_id=:user and "+ELIGIBLE
            +" order by r.recommendation_id,r.created_at desc,r.id desc)";
    /**
     * 지문마다 상태를 정한 답. 최종 답(이해함·알고 있던 내용)이 있으면 그 가운데 처음 것({@link #finalAnswer}와 같다), 없으면 가장 최근 답이다.
     */
    private static final String ANSWERED="""
        answered as(select distinct on(r.recommendation_id) r.recommendation_id,f.action,f.created_at answered_at
          from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
         where f.user_id=:user
         order by r.recommendation_id,(f.action in ('understood','known')) desc,
          case when f.action in ('understood','known') then f.created_at end,case when f.action in ('understood','known') then f.id end,
          f.created_at desc,f.id desc)
        """;
    private static final String KEYWORDS="coalesce((select jsonb_agg(c.value->>'label' order by c.ordinality) from jsonb_array_elements(case when jsonb_typeof(r.detail->'path'->'concepts')='array' then r.detail->'path'->'concepts' else '[]'::jsonb end) with ordinality c),'[]'::jsonb)";
    private static final String EXTERNAL="(select jsonb_build_object('summary',k.summary,'sourceUrl',k.source_url) from recommendation_external_knowledge k where k.user_id=r.user_id and k.result_id=r.id and k.status='found')";
    /**
     * 근거 a·b는 결과의 전제 근거 노트 두 개다. 가장 새 결과를 낸 작업의 요청 노트가 전제 근거면 그 노트를 a로 두고,
     * 아니면 노트 id 순으로 첫 노트를 a로 둔다. 도출(DERIVE)은 작업의 모든 문서를 받으므로 요청 노트 없이 다른 두 노트 사이에서
     * 나온 결과도 있다(#198). 근거 노트의 지금 주제(미분류나 지워진 노트는 null)를 함께 준다.
     */
    private static final String SIDES="""
        ,'a',ea.v,'aTopicId',(select n.topic_id from note n where n.user_id=r.user_id and n.id=(ea.v->>'noteId')::uuid)
        ,'b',eb.v,'bTopicId',(select n.topic_id from note n where n.user_id=r.user_id and n.id=(eb.v->>'noteId')::uuid)
        """;
    private static final String SIDE_JOINS=" join analysis_job j on j.id=r.job_id and j.user_id=r.user_id"
            +"""
             left join lateral(select s.original_note_id note from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
               where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise')
               order by (s.original_note_id=j.note_id) desc,s.original_note_id limit 1) pa on true
            """
            +" left join lateral(select "+EVIDENCE.formatted("s.original_note_id=pa.note")+" v) ea on true"
            +" left join lateral(select "+EVIDENCE.formatted("s.original_note_id<>pa.note")+" v) eb on true";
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
     * 사용자가 지금 답할 수 있는 추천: 최종 답이 없고(답하지 않았거나 이해가 안 됨만 남김) 근거 문장이 모두 지금 본문에 있는 지문.
     * 근거를 잃은 답 대기 추천은 여기에 나오지 않는다(거둠). 행마다 status(pending·confused), 카드 내용, 근거 a·b와 그 노트의 지금 주제를 준다.
     * 가장 새 결과가 새로 나온 순(created_at 최신순, 같으면 지문 순)이며 최대 {@link #OPEN_LIMIT}개다.
     */
    public List<JsonNode> open(UUID user) {
        return db.rows("with "+LATEST+","+ANSWERED+"""
          select jsonb_build_object('id',r.recommendation_id,'resultId',r.id,'status',coalesce(a.action,'pending'),'revision',r.recommendation_revision,
            'conclusion',r.conclusion,'createdAt',r.created_at,'relatedKeywords',"""+KEYWORDS+",'externalKnowledge',"+EXTERNAL+SIDES+")::text from latest r"+SIDE_JOINS+"""
           left join answered a on a.recommendation_id=r.recommendation_id
          where (a.action is null or a.action='confused') and ea.v is not null and eb.v is not null and"""+INTACT+"""
          order by r.created_at desc,r.recommendation_id limit :limit
          """,Map.of("user",user,"limit",OPEN_LIMIT));
    }
    /** {@link #open} 가운데 이 노트가 근거 a나 b인 추천. 같은 순서로 최대 limit개. */
    public List<JsonNode> openFor(UUID user,UUID note,int limit) {
        String id=note.toString();
        return open(user).stream().filter(row->id.equals(row.path("a").path("noteId").asString()) || id.equals(row.path("b").path("noteId").asString())).limit(limit).toList();
    }
    /** 추천 id(지문)의 가장 새 결과를 잠근다. 피드백은 이 결과에 기록한다. intact는 근거 문장이 모두 지금 본문에 있는지다. */
    public JsonNode lockResult(UUID user,UUID id) {
        return db.one("select (to_jsonb(r)||jsonb_build_object('intact',"+INTACT+"))::text from analysis_result r where r.user_id=:user and r.recommendation_id=:id and "+ELIGIBLE
                +" order by r.created_at desc,r.id desc limit 1 for update",Map.of("user",user,"id",id));
    }
    /** 챗봇 배경 자료: 추천 id의 가장 새 결과, 요청 노트, 경로 개념 이름, 노트별 대표 근거 문장. */
    public JsonNode chatCard(UUID user,UUID id) {
        return db.one("""
          select jsonb_build_object('conclusion',r.conclusion,'requestedNoteId',j.note_id,
           'keywords',"""+KEYWORDS+"""
           ,'evidence',coalesce((select jsonb_agg(x.v order by x.requested desc,x.note) from(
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
     * 뒤이어 이해함·알고 있던 내용으로 답했거나 가장 새 결과의 근거 문장이 지금 본문에 없는 추천은 뺀다.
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
          where"""+INTACT,Map.of("user",user));
    }
    /**
     * 전체 그래프 v2(설계서 6장): 사용자가 답한 추천마다 행 하나.
     * <ul>
     *   <li>action은 {@link #ANSWERED}가 정한 답(understood·confused·known)이고 answeredAt은 그 답의 시각이다.</li>
     *   <li>같은 지문의 가장 새 결과(카드와 같은 자격 조건)를 하나 붙인다. 자격 있는 결과가 없으면 행이 없다.</li>
     *   <li>intact는 근거 문장이 모두 지금 본문에 있는지, aExists·bExists는 근거 노트가 지워지지 않았는지다.
     *       근거 a·b와 노트의 지금 주제(aTopicId·bTopicId)는 {@link #open}과 같은 방식(전제 근거 노트 두 개)으로 고른다.</li>
     * </ul>
     * 모든 조인은 같은 user_id로 묶는다. 순서는 정하지 않는다(서비스가 센 뒤 정렬하고 자른다).
     */
    public List<JsonNode> bridges(UUID user) {
        return db.rows("with "+LATEST+","+ANSWERED+"""
          select jsonb_build_object('id',r.recommendation_id,'action',a.action,'answeredAt',a.answered_at,'revision',r.recommendation_revision,
            'conclusion',r.conclusion,'relatedKeywords',"""+KEYWORDS+",'externalKnowledge',"+EXTERNAL+",'intact',"+INTACT+SIDES+"""
            ,'aExists',exists(select 1 from note n where n.user_id=r.user_id and n.id=(ea.v->>'noteId')::uuid)
            ,'bExists',exists(select 1 from note n where n.user_id=r.user_id and n.id=(eb.v->>'noteId')::uuid))::text
          from latest r join answered a on a.recommendation_id=r.recommendation_id"""+SIDE_JOINS,Map.of("user",user));
    }
    public void feedback(UUID user,UUID result,String action) {
        db.write("insert into recommendation_feedback(id,user_id,result_id,action) values(:id,:user,:result,:action)",Map.of("id",UUID.randomUUID(),"user",user,"result",result,"action",action));
    }
}
