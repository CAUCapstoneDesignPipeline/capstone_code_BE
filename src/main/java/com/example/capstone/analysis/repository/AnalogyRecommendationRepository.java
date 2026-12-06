package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 비슷한 개념 추천 카드(kind=analogy)의 조회. 기존 추천({@link RecommendationRepository})은 이 카드를 읽지 않으므로
 * 서비스가 이 사용자에게 기능이 켜져 있을 때만 이 저장소를 불러 두 결과를 합친다.
 * 카드는 주장(claim_id) 하나이고 주장은 지문 하나다. 내용은 주장의 가장 새 결과이며, 답은 주장에 묶인 모든 결과에 적용된다.
 * 행의 모양은 기존 추천의 행과 같고(id=주장 id, a·b=첫 대응 항목의 근거) 카드 내용은 analogy에 담는다.
 * a는 가장 새 결과를 낸 작업의 요청 노트 쪽이다.
 */
@Repository
public class AnalogyRecommendationRepository {
    /** 한 작업 조회가 돌려주는 비슷한 개념 카드 수 상한. 노트가 근거인 답 대기 카드의 상한이기도 하다. */
    public static final int CARD_LIMIT=3;
    private final AnalysisStore db;
    public AnalogyRecommendationRepository(AnalysisStore db) { this.db=db; }

    private static String open(String extraWhere) {
        return "with "+AnalogySql.MEMBERS+","+AnalogySql.ANSWERED+"""
          select jsonb_build_object('id',r.claim_id,'resultId',r.id,'status',coalesce(a.action,'pending'),'revision',r.recommendation_revision,
            'conclusion',r.conclusion,'createdAt',r.created_at,'relatedKeywords','[]'::jsonb,"""+AnalogySql.CARD+")::text from a_members r"+AnalogySql.NOTE_JOINS+"""
           left join a_answered a on a.claim_id=r.claim_id
          where """+AnalogySql.OPEN+extraWhere+" order by r.created_at desc,r.claim_id limit :limit";
    }
    /** 사용자가 지금 답할 수 있는 카드. 가장 새 결과가 나온 순(같으면 주장 id 순)이며 최대 {@link RecommendationRepository#OPEN_LIMIT}개다. */
    public List<JsonNode> open(UUID user) {
        return db.rows(open(""),Map.of("user",user,"limit",RecommendationRepository.OPEN_LIMIT));
    }
    /** {@link #open} 가운데 이 노트가 근거 a나 b인 카드. 같은 순서로 최대 limit개. */
    public List<JsonNode> openFor(UUID user,UUID note,int limit) {
        return db.rows(open(" and (r.a_note_id=:note or r.b_note_id=:note)"),Map.of("user",user,"note",note,"limit",limit));
    }
    /** 이 노트가 근거(a 또는 b)인 카드 가운데 최종 답이 없고 근거가 살아 있는 것의 수. 이해가 안 됨만 남긴 카드도 센다. */
    public int openCount(UUID user,UUID note) {
        return openCount(db,user,note);
    }
    static int openCount(AnalysisStore db,UUID user,UUID note) {
        JsonNode row=db.one("with "+AnalogySql.MEMBERS+","+AnalogySql.ANSWERED+" select jsonb_build_object('count',count(*))::text from a_members r left join a_answered a on a.claim_id=r.claim_id"
                +" where "+AnalogySql.OPEN+" and (r.a_note_id=:note or r.b_note_id=:note)",Map.of("user",user,"note",note));
        return row==null?0:row.path("count").asInt();
    }
    /**
     * 사용자가 답한 카드마다 행 하나(전체 그래프 v2). {@link RecommendationRepository#bridges}와 같은 모양이며 근거 노트가 지워졌으면
     * a·b가 없다(근거 소실로만 센다). intact는 근거 문장이 모두 지금 본문에 있는지다.
     */
    public List<JsonNode> bridges(UUID user) {
        return db.rows("with "+AnalogySql.MEMBERS+","+AnalogySql.ANSWERED+"""
          select jsonb_build_object('id',r.claim_id,'action',a.action,'answeredAt',a.answered_at,'revision',r.recommendation_revision,
            'conclusion',r.conclusion,'relatedKeywords','[]'::jsonb,'intact',r.intact,"""+AnalogySql.CARD+"""
            ,'aExists',na.id is not null,'bExists',nb.id is not null)::text
          from a_members r"""+AnalogySql.NOTE_JOINS+" join a_answered a on a.claim_id=r.claim_id",Map.of("user",user));
    }
    /**
     * 카드 id(주장 id)의 대표 결과를 잠근다. 피드백은 이 결과에 기록한다. {@link RecommendationRepository#lockResult}와 같은 모양
     * (결과 행 + claim_id + intact)이다. 없으면 null이다.
     */
    public JsonNode lockResult(UUID user,UUID id) {
        return db.one("with "+AnalogySql.MEMBERS+" select (to_jsonb(r)||jsonb_build_object('intact',m.intact))::text from analysis_result r join a_members m on m.id=r.id"
                +" where r.user_id=:user and m.claim_id=:id for update of r",Map.of("user",user,"id",id));
    }
    /** 이해함·알고 있던 내용은 최종 답이다. 주장에 묶인 결과에 남긴 답 가운데 처음 것을 준다. 없으면 null이다. */
    public String finalAnswer(UUID user,UUID claim) {
        JsonNode row=db.one("""
          select to_jsonb(f.action)::text from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
          where f.user_id=:user and f.action in ('understood','known') and r.kind='analogy' and r.claim_id=:claim
          order by f.created_at,f.id limit 1
          """,Map.of("user",user,"claim",claim));
        return row==null?null:row.asString();
    }
    /**
     * 챗봇 배경 자료: 카드 id(주장 id)의 공통 발상, 다른 점, 두 문단의 제목 경로, 두 노트의 지금 제목, 앞의 대응 항목 두 개(항목 이름과 양쪽 근거 문장).
     * 두 노트가 있고 근거가 살아 있는 카드만 준다. 한쪽 노트를 지웠거나 근거 문장이 지금 본문에 없으면 null이라(없는 추천과 같은 404),
     * 지운 노트의 문장이 AI 요청에 실리지 않는다.
     */
    public JsonNode chatCard(UUID user,UUID id) {
        return db.one("with "+AnalogySql.MEMBERS+"""
          select jsonb_build_object('analogy',true,'idea',r.conclusion,'difference',r.difference,'headingPathA',r.a_heading_path,'headingPathB',r.b_heading_path,
           'noteTitleA',coalesce(na.title,''),'noteTitleB',coalesce(nb.title,''),
           'items',coalesce((select jsonb_agg(jsonb_build_object('itemA',i.a_item,'itemB',i.b_item,'quoteA',i.a_quote,'quoteB',i.b_quote) order by i.ordinal)
             from analysis_analogy_item i where i.result_id=r.id and i.ordinal<2),'[]'::jsonb))::text
          from a_members r"""+AnalogySql.NOTE_JOINS+" where r.claim_id=:id and na.id is not null and nb.id is not null and r.intact",Map.of("user",user,"id",id));
    }
}
