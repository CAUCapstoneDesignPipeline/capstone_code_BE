package com.example.capstone.analysis.repository;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.domain.AnalysisResultKind;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;

/**
 * 비슷한 개념 카드의 저장. 흐름은 publish·openCardCount·prior만 부른다.
 * 카드 하나는 analysis_result(kind=analogy) 한 행, analysis_analogy 한 행, analysis_analogy_item 2~3행이다.
 * 근거는 analysis_result_evidence가 아니라 analysis_analogy_item에 둔다(노트를 직접 가리킨다).
 * 지문과 주장은 사용자 + 종류 + 두 쪽(노트 id, 문단 위치 키)이며 두 쪽을 노트 id 순으로 놓아 방향이 없다.
 * 그래서 B 노트에서 찾은 같은 문단 쌍도 같은 카드다. 주장 키에는 공통 발상 문장을 넣지 않는다(다시 쓸 때마다 달라진다).
 */
@Repository
public class AnalogyResultRepository {
    private static final Logger log=LoggerFactory.getLogger(AnalogyResultRepository.class);
    private static final String RS="\u001e",US="\u001f",GS="\u001d";
    private final AnalysisStore db;

    public AnalogyResultRepository(AnalysisStore db) {
        this.db = db;
    }

    /**
     * 작업을 게시한 뒤 카드만 붙이는 트랜잭션(AnalysisWorkService.publishAnalogies) 안에서 부른다. 카드마다 analysis_result(kind=analogy)와 analysis_analogy,
     * analysis_analogy_item 행을 쓴다. 지문·주장·내용 해시와 recommendation_revision은 여기서 정한다.
     * 같은 지문의 앞 결과와 내용(공통 발상, 다른 점, 대응 항목의 이름과 근거 구간)이 다르면 revision을 올리고 같으면 그대로 둔다.
     * 저장할 수 없는 카드(DB 제약에 어긋나거나 한쪽 노트가 이미 지워짐)와 같은 지문의 중복 카드는 건너뛴다. 한 카드 때문에
     * 다른 카드까지 저장되지 않는 일을 막기 위해서다. 근거 문장과 노트 본문의 대조는 흐름이 저장 전에 한다.
     */
    public void publish(Work work, List<AnalogyCard> cards) {
        Set<String> seen=new HashSet<>();
        for(AnalogyCard supplied:cards) {
            AnalogyCard card=anchored(work,supplied);
            if(!storable(card)) { log.warn("비슷한 개념 카드를 저장하지 않았다: 제약에 맞지 않는다. job={}",work.id());continue; }
            Keys keys=keys(work.userId(),card);
            if(!seen.add(keys.fingerprint())) continue;
            // 저장하는 동안 노트가 지워지지 않게 잠근다. 지워진 노트를 가리키면 FK 위반으로 작업의 게시가 통째로 실패한다.
            JsonNode locked=db.one("select jsonb_build_object('count',count(*))::text from (select n.id from note n where n.user_id=:user and n.id in(:notes) for key share) x",
                    Map.of("user",work.userId(),"notes",List.of(card.a().noteId(),card.b().noteId())));
            if(locked==null || locked.path("count").asInt()!=2) { log.warn("비슷한 개념 카드를 저장하지 않았다: 근거 노트가 없다. job={}",work.id());continue; }
            insert(work,card,keys);
        }
    }

    /**
     * 그 노트가 근거(a 또는 b)인 비슷한 개념 카드 가운데 최종 답이 없고 근거가 살아 있는 것의 수. 노트당 상한 3장을 볼 때 쓴다.
     * 이해가 안 됨만 남긴 카드도 답 대기라 센다. 근거 문장이 지금 본문에 없거나 노트가 지워진 카드는 세지 않는다.
     */
    public int openCardCount(UUID userId, UUID noteId) {
        return AnalogyRecommendationRepository.openCount(db,userId,noteId);
    }

    /** 흐름이 대응을 쓰기 전에 보는 문단 쌍 하나. 방향은 상관없다(지문이 두 쪽을 노트 id 순으로 놓는다). */
    public record Pair(AnalogyCard.Side a, AnalogyCard.Side b) { }
    /**
     * 그 쌍의 카드가 이미 있을 때의 상태. SETTLED는 다시 쓰지 않는다: 최종 답(이해함·알고 있던 내용)이 있거나, 답 대기 카드
     * (답이 없거나 이해가 안 됨만 남김)의 근거가 살아 있고 두 문단의 글(textSha256)이 그 카드를 쓸 때와 같다.
     * OPEN은 근거가 살아 있는 답 대기 카드가 있지만 문단 글이 바뀌었다: 다시 쓸 수 있고, 다시 써도 같은 카드라 답 대기 카드 수가 늘지 않는다.
     */
    public enum Prior { SETTLED, OPEN }

    /**
     * 문단 쌍마다 이미 정리됐는지(계약 "같은 추천으로 보는 기준"). 지문은 {@link #publish}와 같은 식이며 주장의 가장 새 결과와 그 주장의 답으로 정한다.
     * 결과에 없는 쌍은 카드가 없거나, 있어도 근거를 잃은 답 대기 카드다(다시 쓰면 답 대기 카드가 하나 는다).
     */
    public Map<Pair,Prior> prior(UUID userId, List<Pair> pairs) {
        var claims=new LinkedHashMap<Pair,UUID>();
        for(Pair pair:pairs) if(pair.a()!=null && pair.b()!=null && pair.a().noteId()!=null && pair.b().noteId()!=null)
            claims.put(pair,AnalysisResultRepository.claimId(AiResponseValidator.hash("analogy-claim-v1"+RS+input(userId,pair.a(),pair.b()))));
        if(claims.isEmpty()) return Map.of();
        var rows=new java.util.HashMap<UUID,JsonNode>();
        for(JsonNode row:db.rows("with "+AnalogySql.MEMBERS+","+AnalogySql.ANSWERED+"""
          select jsonb_build_object('claim',r.claim_id,'action',a.action,'intact',r.intact,
           'aNote',r.a_note_id,'bNote',r.b_note_id,'aSha',r.a_text_sha256,'bSha',r.b_text_sha256)::text
          from a_members r left join a_answered a on a.claim_id=r.claim_id where r.claim_id in (:claims)
          """,Map.of("user",userId,"claims",List.copyOf(new HashSet<>(claims.values())))))
            rows.put(UUID.fromString(row.path("claim").asString()),row);
        var out=new LinkedHashMap<Pair,Prior>();
        claims.forEach((pair,claim)->{
            JsonNode row=rows.get(claim);if(row==null) return;
            String action=row.path("action").asString("");
            if(action.equals("understood") || action.equals("known")) { out.put(pair,Prior.SETTLED);return; }
            if(!row.path("intact").asBoolean()) return;
            out.put(pair,same(row,pair.a()) && same(row,pair.b())?Prior.SETTLED:Prior.OPEN);
        });
        return out;
    }
    /** 카드를 쓸 때의 그 쪽 문단 글이 지금과 같은가. 카드의 a·b는 그 결과를 낸 작업 기준이라 노트 id로 맞춘다. */
    private static boolean same(JsonNode row,AnalogyCard.Side side) {
        String note=side.noteId().toString();
        if(note.equals(row.path("aNote").asString(""))) return row.path("aSha").asString("").equals(side.textSha256());
        if(note.equals(row.path("bNote").asString(""))) return row.path("bSha").asString("").equals(side.textSha256());
        return false;
    }

    /** a가 작업의 요청 노트가 되게 한다. 흐름이 b쪽을 요청 노트로 넘기면 두 쪽을 맞바꾼다(카드의 A는 지금 노트다). */
    private static AnalogyCard anchored(Work work,AnalogyCard card) {
        if(work.noteId()==null || !work.noteId().equals(card.b().noteId()) || work.noteId().equals(card.a().noteId())) return card;
        var items=card.items().stream().map(i->new AnalogyCard.Item(i.bItem(),i.aItem(),i.bStartOffset(),i.bEndOffset(),i.bQuote(),i.aStartOffset(),i.aEndOffset(),i.aQuote())).toList();
        return new AnalogyCard(card.b(),card.a(),card.idea(),card.difference(),card.similarity(),items);
    }

    /** analysis_analogy·analysis_analogy_item·analysis_result의 제약과 같다. 어기면 INSERT가 실패해 작업의 게시 트랜잭션이 깨진다. */
    private static boolean storable(AnalogyCard card) {
        var a=card.a();var b=card.b();
        if(a==null || b==null || a.noteId()==null || b.noteId()==null || a.noteId().equals(b.noteId())) return false;
        if(a.noteVersion()<0 || b.noteVersion()<0) return false;
        for(var side:List.of(a,b)) {
            if(side.headingPath().size()>6 || side.positionKey()==null || side.positionKey().isEmpty()
                    || side.positionKey().length()>com.example.capstone.analysis.service.AnalogyIndexService.POSITION_KEY_LIMIT) return false;
            if(side.textSha256()==null || !side.textSha256().matches("[0-9a-f]{64}")) return false;
        }
        if(card.idea()==null || card.idea().isBlank()) return false;
        if(card.difference()==null || card.difference().isEmpty() || length(card.difference())>500) return false;
        if(!Double.isFinite(card.similarity())) return false;
        if(card.items().isEmpty() || card.items().size()>3) return false;
        for(var item:card.items()) {
            if(!name(item.aItem()) || !name(item.bItem())) return false;
            if(item.aStartOffset()<0 || item.aEndOffset()<=item.aStartOffset() || item.aQuote()==null || item.aQuote().isEmpty()) return false;
            if(item.bStartOffset()<0 || item.bEndOffset()<=item.bStartOffset() || item.bQuote()==null || item.bQuote().isEmpty()) return false;
        }
        return true;
    }
    private static boolean name(String value) { return value!=null && length(value)>=1 && length(value)<=80; }
    private static int length(String value) { return value.codePointCount(0,value.length()); }

    private record Keys(String fingerprint,UUID recommendation,String claim,UUID claimId,String content) { }

    /**
     * 지문 = 사용자 + 종류 + (노트 id, 위치 키) 두 개. 두 쪽을 노트 id(문자열) 순으로 놓는다.
     * 주장 키는 같은 입력에 다른 머리말을 붙이고 주장 id는 기존처럼 앞 32자리다. 추천 id(지문 id)는 기존 추천과 같은 방식이다.
     * 내용 해시는 공통 발상, 다른 점, 대응 항목(이름과 근거 구간)이며 두 쪽을 같은 순서로 놓아 방향과 무관하다.
     */
    private static Keys keys(UUID user,AnalogyCard card) {
        boolean swap=card.a().noteId().toString().compareTo(card.b().noteId().toString())>0;
        var first=swap?card.b():card.a();var second=swap?card.a():card.b();
        String input=input(user,card.a(),card.b());
        String fingerprint=AiResponseValidator.hash("analogy-fingerprint-v1"+RS+input);
        String claim=AiResponseValidator.hash("analogy-claim-v1"+RS+input);
        var content=new StringBuilder(card.idea()).append(RS).append(card.difference());
        for(var item:card.items()) {
            content.append(RS);
            var lo=swap?span(item.bItem(),item.bStartOffset(),item.bEndOffset(),item.bQuote()):span(item.aItem(),item.aStartOffset(),item.aEndOffset(),item.aQuote());
            var hi=swap?span(item.aItem(),item.aStartOffset(),item.aEndOffset(),item.aQuote()):span(item.bItem(),item.bStartOffset(),item.bEndOffset(),item.bQuote());
            content.append(first.noteId()).append(GS).append(lo).append(GS).append(second.noteId()).append(GS).append(hi);
        }
        UUID recommendation=UUID.nameUUIDFromBytes(("recommendation:"+fingerprint).getBytes(StandardCharsets.UTF_8));
        return new Keys(fingerprint,recommendation,claim,AnalysisResultRepository.claimId(claim),AiResponseValidator.hash(content.toString()));
    }
    /** 지문·주장 키의 입력: 사용자 + 종류 + (노트 id, 위치 키) 두 개를 노트 id(문자열) 순으로. */
    private static String input(UUID user,AnalogyCard.Side a,AnalogyCard.Side b) {
        boolean swap=a.noteId().toString().compareTo(b.noteId().toString())>0;
        var first=swap?b:a;var second=swap?a:b;
        return user+RS+AnalysisResultKind.ANALOGY+RS+first.noteId()+US+first.positionKey()+RS+second.noteId()+US+second.positionKey();
    }
    private static String span(String name,int start,int end,String quote) { return name+US+start+":"+end+US+quote; }

    private void insert(Work work,AnalogyCard card,Keys keys) {
        JsonNode previous=db.one("""
          select jsonb_build_object('revision',recommendation_revision,'content',content_sha256)::text from analysis_result
          where user_id=:user and recommendation_id=:recommendation and job_id<>:job order by created_at desc,id desc limit 1
          """,Map.of("user",work.userId(),"recommendation",keys.recommendation(),"job",work.id()));
        int revision=previous==null?1:previous.path("revision").asInt()+(previous.path("content").asString().equals(keys.content())?0:1);
        // 같은 작업에 같은 카드를 다시 게시해도 같은 행이다.
        UUID result=UUID.nameUUIDFromBytes(("analogy-result:"+work.id()+":"+keys.fingerprint()).getBytes(StandardCharsets.UTF_8));
        var p=new LinkedHashMap<String,Object>();
        p.put("id",result);p.put("user",work.userId());p.put("job",work.id());p.put("ref","analogy:"+keys.fingerprint());p.put("identity",keys.fingerprint());
        p.put("conclusion",card.idea());p.put("fingerprint",keys.fingerprint());p.put("recommendation",keys.recommendation());p.put("revision",revision);
        p.put("content",keys.content());p.put("claim",keys.claim());p.put("claimId",keys.claimId());
        // 공통 발상은 결론 자리에 둔다. 검사를 통과한 카드만 저장하므로 저장 조건 열은 늘 conclusion·sound다. 근거 노트 목록·경로 개념은 쓰지 않는다.
        db.write("""
          insert into analysis_result(id,user_id,job_id,external_ref,identity_sha256,kind,conclusion,conditions,trace,detail,derivation_status,soundness,novelty_note_ids,
           fingerprint_sha256,recommendation_id,recommendation_revision,content_sha256,claim_sha256,claim_id)
          values(:id,:user,:job,:ref,:identity,'analogy',:conclusion,'[]'::jsonb,'[]'::jsonb,'{}'::jsonb,'conclusion','sound','[]'::jsonb,
           :fingerprint,:recommendation,:revision,:content,:claim,:claimId)
          on conflict do nothing
          """,p);
        var a=card.a();var b=card.b();
        var q=new LinkedHashMap<String,Object>();
        q.put("result",result);q.put("user",work.userId());q.put("job",work.id());q.put("aNote",a.noteId());q.put("bNote",b.noteId());q.put("aVersion",a.noteVersion());q.put("bVersion",b.noteVersion());
        q.put("aHeading",db.json(a.headingPath()));q.put("bHeading",db.json(b.headingPath()));q.put("aKey",a.positionKey());q.put("bKey",b.positionKey());
        q.put("aSha",a.textSha256());q.put("bSha",b.textSha256());q.put("difference",card.difference());q.put("similarity",(float)card.similarity());
        db.write("""
          insert into analysis_analogy(result_id,user_id,job_id,a_note_id,b_note_id,a_note_version,b_note_version,a_heading_path,b_heading_path,
           a_position_key,b_position_key,a_text_sha256,b_text_sha256,difference,similarity)
          values(:result,:user,:job,:aNote,:bNote,:aVersion,:bVersion,cast(:aHeading as jsonb),cast(:bHeading as jsonb),:aKey,:bKey,:aSha,:bSha,:difference,:similarity)
          on conflict do nothing
          """,q);
        List<AnalogyCard.Item> items=new ArrayList<>(card.items());
        for(int ordinal=0;ordinal<items.size();ordinal++) {
            var item=items.get(ordinal);
            var r=new LinkedHashMap<String,Object>();
            r.put("result",result);r.put("ordinal",(short)ordinal);r.put("aItem",item.aItem());r.put("bItem",item.bItem());
            r.put("aStart",item.aStartOffset());r.put("aEnd",item.aEndOffset());r.put("aQuote",item.aQuote());
            r.put("bStart",item.bStartOffset());r.put("bEnd",item.bEndOffset());r.put("bQuote",item.bQuote());
            db.write("""
              insert into analysis_analogy_item(result_id,ordinal,a_item,b_item,a_start_offset,a_end_offset,a_quote,b_start_offset,b_end_offset,b_quote)
              values(:result,:ordinal,:aItem,:bItem,:aStart,:aEnd,:aQuote,:bStart,:bEnd,:bQuote) on conflict do nothing
              """,r);
        }
    }
}
