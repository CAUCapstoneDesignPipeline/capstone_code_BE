package com.example.capstone.analysis.repository;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.domain.AnalysisResultKind;
import com.example.capstone.analysis.domain.LinkCard;

/**
 * 연결형 카드의 저장. 카드 하나는 analysis_result(kind=link) 한 행, analysis_link 한 행이고, 첫 웹 출처가 있으면
 * recommendation_external_knowledge(status=found) 한 행이다. 근거 문장 두 개는 analysis_link에 둔다(노트를 직접 가리킨다).
 * <ul>
 *   <li>주장(화면의 카드 id) = 사용자 + 종류(link) + 두 근거 노트 + 정규화한 결론. 기존 추천의 주장 키 규칙에 종류를 더한 것이라
 *       같은 노트 쌍의 새 결론 추천과 합쳐지지 않고, 결론 문장이 바뀌면 새 카드다.</li>
 *   <li>지문(recommendation_id) = 사용자 + AI의 쌍 지문. 같은 쌍에서 내용(결론·근거 구간·확인 결과·출처)이 바뀌면 recommendation_revision을 올린다.</li>
 * </ul>
 * 근거 문장과 노트 본문의 대조, 출처 URL의 안전 검사는 실행 흐름이 저장 전에 한다.
 */
@Repository
public class LinkResultRepository {
    private static final Logger log=LoggerFactory.getLogger(LinkResultRepository.class);
    private static final String RS="\u001e",US="\u001f";
    private static final Set<String> REACH=Set.of("derived","extended","hop");
    private static final Set<String> WARNINGS=Set.of("conclusion_may_be_wrong","note_may_be_wrong");
    private final AnalysisStore db;

    public LinkResultRepository(AnalysisStore db) {
        this.db=db;
    }

    /**
     * 작업 jobId의 결과로 카드를 쓴다. 트랜잭션 안에서 부른다. 작업이 이 사용자의 것이 아니면 아무것도 쓰지 않는다.
     * 카드의 a가 작업의 요청 노트가 아니고 b가 그렇다면 두 쪽을 맞바꾸고, 어느 쪽도 아니면 건너뛴다.
     * 저장할 수 없는 카드(DB 제약에 어긋나거나 한쪽 노트가 이미 지워짐)와 같은 작업의 같은 지문 중복 카드도 건너뛴다.
     * 같은 작업에 같은 카드를 다시 게시해도 같은 행이다.
     */
    public void publish(UUID user,UUID job,List<LinkCard> cards) {
        JsonNode owner=db.one("select jsonb_build_object('note',j.note_id)::text from analysis_job j where j.id=:job and j.user_id=:user",Map.of("user",user,"job",job));
        if(owner==null || owner.path("note").isNull()) { log.warn("연결형 카드를 저장하지 않았다: 작업이 없다. job={}",job);return; }
        UUID requested=UUID.fromString(owner.path("note").asString());
        Set<String> seen=new HashSet<>();
        for(LinkCard supplied:cards) {
            LinkCard card=anchored(requested,supplied);
            if(card==null || !storable(card)) { log.warn("연결형 카드를 저장하지 않았다: 제약에 맞지 않는다. job={}",job);continue; }
            Keys keys=keys(user,card);
            if(!seen.add(keys.fingerprint())) continue;
            // 저장하는 동안 노트가 지워지지 않게 잠근다. 지워진 노트를 가리키면 FK 위반으로 게시 트랜잭션이 깨진다.
            JsonNode locked=db.one("select jsonb_build_object('count',count(*))::text from (select n.id from note n where n.user_id=:user and n.id in(:notes) for key share) x",
                    Map.of("user",user,"notes",List.of(card.a().noteId(),card.b().noteId())));
            if(locked==null || locked.path("count").asInt()!=2) { log.warn("연결형 카드를 저장하지 않았다: 근거 노트가 없다. job={}",job);continue; }
            insert(user,job,card,keys);
        }
    }

    private static LinkCard anchored(UUID requested,LinkCard card) {
        if(card==null || card.a()==null || card.b()==null) return null;
        if(requested.equals(card.a().noteId())) return card;
        if(!requested.equals(card.b().noteId())) return null;
        return new LinkCard(card.b(),card.a(),card.conclusion(),card.source(),card.reach(),card.warnings(),card.pairFingerprint());
    }

    /** analysis_link·analysis_result·recommendation_external_knowledge의 제약과 같다. 어기면 INSERT가 실패해 게시 트랜잭션이 깨진다. */
    private static boolean storable(LinkCard card) {
        var a=card.a();var b=card.b();
        if(a.noteId()==null || b.noteId()==null || a.noteId().equals(b.noteId())) return false;
        for(var side:List.of(a,b)) {
            if(side.noteVersion()<0 || side.startOffset()<0 || side.endOffset()<=side.startOffset() || side.quote()==null || side.quote().isEmpty()) return false;
        }
        if(card.conclusion()==null || card.conclusion().isBlank()) return false;
        if(card.pairFingerprint()==null || !card.pairFingerprint().matches("[0-9a-f]{64}")) return false;
        // 계약의 RecommendationLink.reach는 null이 아니다. 확인을 통과한(ready) 카드만 게시되므로 reach가 없으면 저장하지 않는다.
        if(card.reach()==null || !REACH.contains(card.reach())) return false;
        if(!WARNINGS.containsAll(card.warnings())) return false;
        // 연결형 카드의 externalKnowledge는 늘 값이 있다(rules.md). ready 카드는 출처가 하나 이상이므로 출처가 없으면 저장하지 않는다.
        var source=card.source();
        if(source==null || (source.summary()==null || source.url()==null || length(source.summary())<1 || length(source.summary())>300
                || length(source.url())<1 || length(source.url())>2048)) return false;
        return true;
    }
    private static int length(String value) { return value.codePointCount(0,value.length()); }

    private record Keys(String fingerprint,UUID recommendation,String claim,UUID claimId,String content) { }

    private static Keys keys(UUID user,LinkCard card) {
        String fingerprint=AiResponseValidator.hash("link-fingerprint-v1"+RS+user+RS+card.pairFingerprint());
        var notes=new java.util.TreeSet<String>(List.of(card.a().noteId().toString(),card.b().noteId().toString()));
        String claim=AiResponseValidator.hash("recommendation-claim-v1"+RS+user+RS+AnalysisResultKind.LINK+RS+String.join(",",notes)+RS+normalized(card.conclusion()));
        // 내용은 두 쪽을 노트 id 순으로 놓아 방향과 무관하다.
        boolean swap=card.a().noteId().toString().compareTo(card.b().noteId().toString())>0;
        var first=swap?card.b():card.a();var second=swap?card.a():card.b();
        String source=card.source()==null?"":card.source().summary()+US+card.source().url();
        String content=AiResponseValidator.hash(card.conclusion()+RS+span(first)+RS+span(second)+RS+(card.reach()==null?"":card.reach())
                +RS+String.join(US,warnings(card))+RS+source);
        UUID recommendation=UUID.nameUUIDFromBytes(("recommendation:"+fingerprint).getBytes(StandardCharsets.UTF_8));
        return new Keys(fingerprint,recommendation,claim,AnalysisResultRepository.claimId(claim),content);
    }
    private static String span(LinkCard.Side side) { return side.noteId()+US+side.startOffset()+":"+side.endOffset()+US+side.quote(); }
    /** 경고는 중복을 빼고 받은 순서대로 둔다. */
    private static List<String> warnings(LinkCard card) { return new ArrayList<>(new LinkedHashSet<>(card.warnings())); }
    /** 기존 주장 키(AnalysisResultRepository.claimSha256)와 같은 정규화: NFC, ASCII 공백을 한 칸으로 줄이고 앞뒤를 지운 뒤 ASCII만 소문자로. */
    private static String normalized(String conclusion) {
        String text=Normalizer.normalize(conclusion,Normalizer.Form.NFC).replaceAll("[ \\t\\n\\r\\f\\x0B]+"," ").replaceAll("^ | $","");
        var lower=new StringBuilder(text.length());
        for(int i=0;i<text.length();i++) { char c=text.charAt(i);lower.append(c>='A'&&c<='Z'?(char)(c+32):c); }
        return lower.toString();
    }

    private void insert(UUID user,UUID job,LinkCard card,Keys keys) {
        JsonNode previous=db.one("""
          select jsonb_build_object('revision',recommendation_revision,'content',content_sha256)::text from analysis_result
          where user_id=:user and recommendation_id=:recommendation and job_id<>:job order by created_at desc,id desc limit 1
          """,Map.of("user",user,"recommendation",keys.recommendation(),"job",job));
        int revision=previous==null?1:previous.path("revision").asInt()+(previous.path("content").asString().equals(keys.content())?0:1);
        UUID result=UUID.nameUUIDFromBytes(("link-result:"+job+":"+keys.fingerprint()).getBytes(StandardCharsets.UTF_8));
        var p=new LinkedHashMap<String,Object>();
        p.put("id",result);p.put("user",user);p.put("job",job);p.put("ref","link:"+keys.fingerprint());p.put("identity",keys.fingerprint());
        p.put("conclusion",card.conclusion());p.put("fingerprint",keys.fingerprint());p.put("recommendation",keys.recommendation());p.put("revision",revision);
        p.put("content",keys.content());p.put("claim",keys.claim());p.put("claimId",keys.claimId());
        // 확인을 통과한 카드만 저장하므로 저장 조건 열은 늘 conclusion·sound다. 근거 노트 목록·경로 개념은 쓰지 않는다.
        int written=db.write("""
          insert into analysis_result(id,user_id,job_id,external_ref,identity_sha256,kind,conclusion,conditions,trace,detail,derivation_status,soundness,novelty_note_ids,
           fingerprint_sha256,recommendation_id,recommendation_revision,content_sha256,claim_sha256,claim_id)
          values(:id,:user,:job,:ref,:identity,'link',:conclusion,'[]'::jsonb,'[]'::jsonb,'{}'::jsonb,'conclusion','sound','[]'::jsonb,
           :fingerprint,:recommendation,:revision,:content,:claim,:claimId)
          on conflict do nothing
          """,p);
        if(written==0 && db.one("select to_jsonb(id)::text from analysis_result where id=:id and user_id=:user and kind='link'",Map.of("id",result,"user",user))==null) return;
        var a=card.a();var b=card.b();
        var q=new LinkedHashMap<String,Object>();
        q.put("result",result);q.put("user",user);q.put("aNote",a.noteId());q.put("bNote",b.noteId());q.put("aVersion",a.noteVersion());q.put("bVersion",b.noteVersion());
        q.put("aStart",a.startOffset());q.put("aEnd",a.endOffset());q.put("aQuote",a.quote());q.put("bStart",b.startOffset());q.put("bEnd",b.endOffset());q.put("bQuote",b.quote());
        q.put("reach",card.reach());q.put("warnings",db.json(warnings(card)));q.put("pair",card.pairFingerprint());
        db.write("""
          insert into analysis_link(result_id,user_id,a_note_id,b_note_id,a_note_version,b_note_version,a_start_offset,a_end_offset,a_quote,
           b_start_offset,b_end_offset,b_quote,reach,warnings,pair_fingerprint)
          values(:result,:user,:aNote,:bNote,:aVersion,:bVersion,:aStart,:aEnd,:aQuote,:bStart,:bEnd,:bQuote,cast(:reach as text),cast(:warnings as jsonb),:pair)
          on conflict do nothing
          """,q);
        if(card.source()!=null) db.write("""
          insert into recommendation_external_knowledge(user_id,result_id,status,summary,source_url) values(:user,:result,'found',:summary,:url)
          on conflict do nothing
          """,Map.of("user",user,"result",result,"summary",card.source().summary(),"url",card.source().url()));
    }
}
