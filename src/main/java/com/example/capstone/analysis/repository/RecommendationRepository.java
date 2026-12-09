package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 추천은 주장(claim_id) 하나다. 주장은 같은 사용자·전제 근거 노트·정규화한 결론의 결과들이고, 지문(recommendation_id) 여럿을 묶는다(#200).
 * 분석 작업은 그 관계를 관찰한 기록이고, 추천의 내용은 주장의 대표 결과다: 자격 조건을 만족하고 근거가 온전한 결과 가운데 가장 새 것,
 * 온전한 것이 없으면 가장 새 것. 답은 주장에 붙어 묶인 지문 전부에 적용된다.
 * 추천을 보일지와 답할 수 있는지는 작업이 아니라 근거 문장이 지금 노트 본문에 그대로 있는지({@link #INTACT})로 정하고,
 * 묶인 결과 가운데 하나라도 온전하면 주장은 살아 있다.
 * 물린 작업(#269, {@link LiveJob})의 결과는 답하지 않은 주장의 모든 조회에서 빠지고, 답한 주장은 지금처럼 남는다.
 */
@Repository
public class RecommendationRepository {
    /**
     * 한 작업이 돌려주는 추천 수의 예전 상한. 외부 지식도 이 카드에만 부른다.
     * "찾은 연결"(connections_home)이 켜진 계정의 노트별 장수는 이 상수가 아니라 설정값(RecommendationProperties)이다.
     */
    public static final int CARD_LIMIT=5;
    /** 답할 수 있는 추천 목록의 상한. */
    public static final int OPEN_LIMIT=500;
    /**
     * 노트가 지워진 작업은 행이 남아도(V24) 없는 작업과 같게 다룬다(지운 노트의 추천 작업 조회는 404).
     * retracted는 물린 작업(#269)인지다. 서비스는 대체된 작업처럼 같은 노트의 더 새 살아 있는 작업을 따른다.
     */
    private static final String JOB="""
        select jsonb_build_object('id',j.id,'noteId',j.note_id,'status',j.status,'lifecycleState',j.lifecycle_state,'createdAt',j.created_at,'finishedAt',j.finished_at,
          'retracted',j.retracted_at is not null)::text
        from analysis_job j join note requested on requested.id=j.note_id and requested.user_id=j.user_id
        """;
    private static final String EVIDENCE="""
        (select jsonb_build_object('noteId',s.original_note_id,'noteTitle',coalesce(n.title,s.title),'noteVersion',s.note_version,
          'startOffset',e.start_offset,'endOffset',e.end_offset,'quote',e.quote)
         from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
          left join note n on n.id=s.note_id and n.user_id=s.user_id
         where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise') and %s
         order by s.original_note_id,e.start_offset,e.end_offset,e.id limit 1)
        """;
    /**
     * 추천 카드의 자격 조건. 비슷한 개념 추천(kind=analogy)과 연결형 카드(kind=link)는 근거를 따로 저장하고 이 저장소의 조회가 읽지 않으므로 종류로 뺀다.
     * 이 조건이 있어 기능이 꺼졌을 때(또는 새 결론 카드만 줄 때) 두 결과와 그 답이 어느 조회에도 섞이지 않는다.
     */
    private static final String ELIGIBLE="r.kind not in ('analogy','link') and r.derivation_status='conclusion' and r.soundness='sound' and coalesce(r.detail->>'hypothesis','false')='false' and r.review_status<>'rejected'";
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
    /** 결과 r의 주장이나 지문에 답(recommendation_feedback)이 있다. {@link #ANSWERED}가 주장의 답으로 보는 범위와 같다. */
    static String answered(String r) {
        return "exists(select 1 from analysis_result ax join recommendation_feedback af on af.result_id=ax.id and af.user_id=ax.user_id"
                +" where ax.user_id="+r+".user_id and (ax.claim_id="+r+".claim_id or ax.recommendation_id="+r+".recommendation_id))";
    }
    /**
     * 지문마다 가장 새 결과(주장의 구성원). 재분석에서 결론 문장이 바뀐 지문은 가장 새 결과의 주장에만 들어가, 옛 문장이 다른 주장으로 되살아나지 않는다.
     * intact는 그 결과의 근거가 온전한지다.
     * 물린 작업(#269)의 결과는 고르기 전에 뺀다. 그러면 같은 지문의 더 오래된 살아 있는 결과가 구성원이 되어 노트를 더하기 전의 대표가 돌아온다.
     * 다만 물린 결과를 빼지 않고 고른 구성원의 주장 가운데 답이 있는 주장(answered_claims)의 결과는 빼지 않는다. 답한 주장은 지금과 같게 보인다.
     */
    private static final String MEMBERS="observed as(select distinct on(r.recommendation_id) r.user_id,r.claim_id,r.recommendation_id from analysis_result r where r.user_id=:user and "+ELIGIBLE
            +" order by r.recommendation_id,r.created_at desc,r.id desc),"
            +"answered_claims as(select o.claim_id from observed o where "+answered("o")+"),"
            +"members as(select distinct on(r.recommendation_id) r.*,"+INTACT+" intact from analysis_result r where r.user_id=:user and "+ELIGIBLE
            +" and ("+LiveJob.resultJobLive("r")+" or r.claim_id in(select c.claim_id from answered_claims c))"
            +" order by r.recommendation_id,r.created_at desc,r.id desc)";
    /**
     * 주장마다 대표: 구성원 가운데 근거가 온전한 가장 새 결과, 없으면 가장 새 결과. intact가 true면 주장이 살아 있다.
     * claim_revision은 구성원의 가장 큰 recommendation_revision이다.
     */
    private static final String LATEST="latest as(select distinct on(m.claim_id) m.*,max(m.recommendation_revision) over(partition by m.claim_id) claim_revision"
            +" from members m order by m.claim_id,m.intact desc,m.created_at desc,m.id desc)";
    /**
     * 주장마다 상태를 정한 답. 최종 답(이해함·알고 있던 내용)이 있으면 그 가운데 처음 것({@link #finalAnswer}와 같다), 없으면 가장 최근 답이다.
     * 같은 주장의 어느 결과에 남긴 답이든, 구성원과 같은 지문의 예전 결과에 남긴 답이든 주장의 답이다.
     */
    private static final String ANSWERED="""
        answered as(select distinct on(m.claim_id) m.claim_id,f.action,f.created_at answered_at
          from members m join analysis_result x on x.user_id=m.user_id and (x.claim_id=m.claim_id or x.recommendation_id=m.recommendation_id)
           join recommendation_feedback f on f.result_id=x.id and f.user_id=x.user_id
         order by m.claim_id,(f.action in ('understood','known')) desc,
          case when f.action in ('understood','known') then f.created_at end,case when f.action in ('understood','known') then f.id end,
          f.created_at desc,f.id desc)
        """;
    /**
     * 검사 결과 순을 정하는 두 값(rules.md "노트별 카드 장수와 순서"). 응답에는 싣지 않고 서비스가 줄 세우는 데만 쓴다.
     * noConditions는 결과의 조건 목록이 비었는지, checkConfidence는 결과에 저장된 검사 판정(매개 개념의 동일성, 경로의 두 간선)의
     * 확신도 가운데 가장 낮은 값이다. 판정은 파이프라인이 저장한 detail.assessment 아래(bridge·edges)에 있다.
     * 판정에 숫자가 없는 결과(도출 결과)는 가장 높은 값 1로 본다.
     */
    private static final String CHECK_KEYS="""
        ,'noConditions',case when jsonb_typeof(r.conditions)='array' then jsonb_array_length(r.conditions)=0 else true end
        ,'checkConfidence',coalesce((select min((v.value->>'confidence')::double precision) from (
           select jsonb_array_elements(case when jsonb_typeof(r.detail->'assessment'->'bridge'->'verdicts')='array' then r.detail->'assessment'->'bridge'->'verdicts' else '[]'::jsonb end) as value
           union all
           select jsonb_array_elements(case when jsonb_typeof(r.detail->'assessment'->'edges'->'verdicts')='array' then r.detail->'assessment'->'edges'->'verdicts' else '[]'::jsonb end)) v
          where jsonb_typeof(v.value->'confidence')='number'),1.0)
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
    /** 같은 노트에서 이 작업 뒤에 만들어진 가장 새 작업. 물린 작업(#269)은 건너뛴다. 대체된 작업과 물린 작업의 조회는 이 작업을 따른다. */
    public JsonNode newestAfter(UUID user,UUID job) {
        return db.one(JOB+"""
           join analysis_job base on base.id=:job and base.user_id=:user and base.note_id=j.note_id
          where j.user_id=:user and (j.created_at,j.id)>(base.created_at,base.id)"""+" and "+LiveJob.live("j")+" order by j.created_at desc,j.id desc limit 1",
                Map.of("user",user,"job",job));
    }
    /**
     * 사용자가 지금 답할 수 있는 추천: 최종 답이 없고(답하지 않았거나 이해가 안 됨만 남김) 근거가 온전한 결과가 하나라도 있는 주장.
     * id는 주장 id, resultId는 대표 결과다.
     * 근거를 잃은 답 대기 추천은 여기에 나오지 않는다(거둠). 행마다 status(pending·confused), 카드 내용, 근거 a·b와 그 노트의 지금 주제를 준다.
     * 가장 새 결과가 새로 나온 순(created_at 최신순, 같으면 지문 순)이며 최대 {@link #OPEN_LIMIT}개다.
     */
    public List<JsonNode> open(UUID user) {
        return db.rows("with "+MEMBERS+","+LATEST+","+ANSWERED+"""
          select jsonb_build_object('id',r.claim_id,'resultId',r.id,'status',coalesce(a.action,'pending'),'revision',r.claim_revision,
            'conclusion',r.conclusion,'createdAt',r.created_at,'relatedKeywords',"""+KEYWORDS+",'externalKnowledge',"+EXTERNAL+CHECK_KEYS+SIDES+")::text from latest r"+SIDE_JOINS+"""
           left join answered a on a.claim_id=r.claim_id
          where (a.action is null or a.action='confused') and ea.v is not null and eb.v is not null and r.intact
          order by r.created_at desc,r.claim_id limit :limit
          """,Map.of("user",user,"limit",OPEN_LIMIT));
    }
    /** {@link #open} 가운데 이 노트가 근거 a나 b인 추천. 같은 순서로 최대 limit개. */
    public List<JsonNode> openFor(UUID user,UUID note,int limit) {
        String id=note.toString();
        return open(user).stream().filter(row->id.equals(row.path("a").path("noteId").asString()) || id.equals(row.path("b").path("noteId").asString())).limit(limit).toList();
    }
    /**
     * 추천 id(주장 id, 또는 예전 응답의 지문 id)가 가리키는 주장의 대표 결과 id. 구성원이 없는 주장(답한 뒤 지문이 다른 문장으로 바뀜)은
     * 그 주장의 가장 새 결과다. :id를 받는다. 두 갈래 모두 비슷한 개념 결과(kind=analogy)와 연결형 카드(kind=link)를 가리키지 않는다(그 카드는 각자의 저장소가 읽는다).
     */
    private static final String TARGET="""
        coalesce((select m.claim_id from members m where m.claim_id=:id or m.recommendation_id=:id limit 1),
          (select x.claim_id from analysis_result x where x.user_id=:user and x.kind not in ('analogy','link') and (x.claim_id=:id or x.recommendation_id=:id) order by x.created_at desc,x.id desc limit 1))
        """;
    /** 구성원이 없는 주장의 갈래도 물린 작업의 결과는 답이 있을 때만 고른다(답하지 않은 물린 주장은 없는 추천과 같은 404). */
    private static final String REPRESENTATIVE="coalesce((select m.id from members m where m.claim_id=("+TARGET+") order by m.intact desc,m.created_at desc,m.id desc limit 1),"
            +"(select y.id from analysis_result y where y.user_id=:user and y.claim_id=("+TARGET+") and "+ELIGIBLE.replace("r.","y.")
            +" and ("+LiveJob.resultJobLive("y")+" or "+answered("y")+") order by y.created_at desc,y.id desc limit 1))";
    /**
     * 추천 id의 대표 결과를 잠근다. 피드백은 이 결과에 기록한다. intact는 대표의 근거가 온전한지로, 주장에 온전한 구성원이 하나라도 있으면 true다.
     * claim_id로 주장을 돌려준다.
     */
    public JsonNode lockResult(UUID user,UUID id) {
        return db.one("with "+MEMBERS+" select (to_jsonb(r)||jsonb_build_object('intact',"+INTACT+"))::text from analysis_result r where r.user_id=:user and r.id="+REPRESENTATIVE
                +" for update of r",Map.of("user",user,"id",id));
    }
    /** 챗봇 배경 자료: 추천 id(주장 id 또는 지문 id)의 대표 결과, 요청 노트, 경로 개념 이름, 노트별 대표 근거 문장. */
    public JsonNode chatCard(UUID user,UUID id) {
        return db.one("with "+MEMBERS+"""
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
          where r.user_id=:user and r.id="""+REPRESENTATIVE,Map.of("user",user,"id",id));
    }
    /** 이해함·알고 있던 내용은 최종 답이다. 이해가 안 됨은 뒤에 최종 답을 받을 수 있다. 주장의 답({@link #ANSWERED})과 같은 범위에서 처음 것을 따른다. */
    public String finalAnswer(UUID user,UUID claim) {
        JsonNode row=db.one("with "+MEMBERS+"""
          select to_jsonb(f.action)::text from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
          where f.user_id=:user and f.action in ('understood','known')
           and (r.claim_id=:claim or r.recommendation_id in(select m.recommendation_id from members m where m.claim_id=:claim))
          order by f.created_at,f.id limit 1
          """,Map.of("user",user,"claim",claim));
        return row==null?null:row.asString();
    }
    /**
     * "이해 안 됨" 키워드(#156): 가장 최근 답이 confused인 추천마다 가장 새 결과의 경로 개념(카드의 relatedKeywords)을 준다.
     * 뒤이어 이해함·알고 있던 내용으로 답했거나 가장 새 결과의 근거 문장이 지금 본문에 없는 추천은 뺀다.
     */
    public List<JsonNode> confusedKeywords(UUID user) {
        return db.rows("""
          with answered as(select distinct on(r.claim_id) r.claim_id,f.action
            from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
           where f.user_id=:user order by r.claim_id,f.created_at desc,f.id desc),
          latest as(select distinct on(r.claim_id) r.* from analysis_result r join answered a on a.claim_id=r.claim_id
           where r.user_id=:user and a.action='confused'"""+" and "+ELIGIBLE+" order by r.claim_id,"+INTACT+" desc,r.created_at desc,r.id desc)"+"""
          select jsonb_build_object('conceptId',c.value->>'conceptId','label',c.value->>'label')::text
           from latest r cross join jsonb_array_elements(case when jsonb_typeof(r.detail->'path'->'concepts')='array' then r.detail->'path'->'concepts' else '[]'::jsonb end) c
          where"""+INTACT,Map.of("user",user));
    }
    /**
     * 전체 그래프 v2(설계서 6장): 사용자가 답한 추천(주장)마다 행 하나.
     * <ul>
     *   <li>action은 {@link #ANSWERED}가 정한 답(understood·confused·known)이고 answeredAt은 그 답의 시각이다.</li>
     *   <li>같은 지문의 가장 새 결과(카드와 같은 자격 조건)를 하나 붙인다. 자격 있는 결과가 없으면 행이 없다.</li>
     *   <li>intact는 근거 문장이 모두 지금 본문에 있는지, aExists·bExists는 근거 노트가 지워지지 않았는지다.
     *       근거 a·b와 노트의 지금 주제(aTopicId·bTopicId)는 {@link #open}과 같은 방식(전제 근거 노트 두 개)으로 고른다.</li>
     * </ul>
     * 모든 조인은 같은 user_id로 묶는다. 순서는 정하지 않는다(서비스가 센 뒤 정렬하고 자른다).
     */
    public List<JsonNode> bridges(UUID user) {
        return db.rows("with "+MEMBERS+","+LATEST+","+ANSWERED+"""
          select jsonb_build_object('id',r.claim_id,'action',a.action,'answeredAt',a.answered_at,'revision',r.claim_revision,
            'conclusion',r.conclusion,'relatedKeywords',"""+KEYWORDS+",'externalKnowledge',"+EXTERNAL+",'intact',r.intact"+SIDES+"""
            ,'aExists',exists(select 1 from note n where n.user_id=r.user_id and n.id=(ea.v->>'noteId')::uuid)
            ,'bExists',exists(select 1 from note n where n.user_id=r.user_id and n.id=(eb.v->>'noteId')::uuid))::text
          from latest r join answered a on a.claim_id=r.claim_id"""+SIDE_JOINS,Map.of("user",user));
    }
    public void feedback(UUID user,UUID result,String action) {
        db.write("insert into recommendation_feedback(id,user_id,result_id,action) values(:id,:user,:result,:action)",Map.of("id",UUID.randomUUID(),"user",user,"result",result,"action",action));
    }
}
