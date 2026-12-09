package com.example.capstone.analysis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.domain.LinkCard;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.service.LinkCardPublisher;
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.mcp.McpIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 연결형 카드의 저장(LinkCardPublisher)과 조회(docs #92). 분석 작업을 끝낸 뒤 실행 흐름과 같은 메서드로 카드를 게시하고,
 * 추천 작업·목록·답하기·챗봇·그래프 v2·기능 목록이 계약(api/openapi.yaml의 link 예시)의 모양으로 돌려주는지,
 * 꺼진 계정의 응답이 그 행이 없을 때와 글자 그대로 같은지 본다.
 */
@SpringBootTest(properties={"capstone.ai.execution.readiness-cache=0s","capstone.ai.enabled=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.required-profiles=fixture","capstone.ai.execution.worker-enabled=false","capstone.ai.external-knowledge.enabled=true",
        "capstone.mcp.enabled=true","capstone.mcp.write-enabled=true","capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(LinkCardReadIntegrationTest.PipelineConfig.class)
class LinkCardReadIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server=server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only",2097152); } catch(Exception e) { throw new IllegalStateException(); } }
    static final PipelineOutput EMPTY=new PipelineOutput(List.of(),List.of(),List.of());
    static final AtomicReference<Function<Work,PipelineOutput>> action=new AtomicReference<>(work->EMPTY);
    @TestConfiguration static class PipelineConfig { @Bean @Primary AnalysisPipeline pipeline() { return work->action.get().apply(work); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url",()->server.baseUri().toString());p.add("capstone.ai.client.service-token",()->"synthetic-token-only");
    }
    // 계약 예시(api/openapi.yaml getRecommendationJob의 link)와 같은 노트·문장·결론·출처
    static final String A_QUOTE="클라이언트는 응답 시간이 초과되면 같은 요청을 재전송한다.";
    static final String B_QUOTE="멱등한 연산은 여러 번 실행해도 한 번 실행한 것과 결과가 같다.";
    static final String A_BODY="# 재시도 정책\n\n네트워크는 언제든 끊길 수 있다. "+A_QUOTE+"\n";
    static final String B_BODY="# HTTP 메서드\n\n"+B_QUOTE+" PUT과 DELETE가 그렇다.\n";
    static final String CONCLUSION="타임아웃이 나면 클라이언트는 같은 요청을 다시 보내기 때문에 서버는 같은 요청을 두 번 받을 수 있어요. 쓰기 요청을 멱등하게(여러 번 실행해도 결과가 같게) 만들면 다시 보낸 요청이 중복 결제나 중복 행을 만들지 않아요.";
    static final LinkCard.Source SOURCE=new LinkCard.Source("HTTP 명세는 PUT·DELETE를 멱등 메서드로 정하고, 멱등한 요청은 응답을 받기 전에 연결이 끊겨도 자동으로 다시 보내도 된다고 설명한다.",
            "https://www.rfc-editor.org/rfc/rfc9110");
    static final List<String> CARD_FIELDS=List.of("id","revision","freshness","evidenceA","evidenceB","externalKnowledge","conclusion","relatedKeywords","kind","link");

    @Autowired AnalysisWorkService work;
    @Autowired LinkCardPublisher publisher;

    record N(UUID id,String title,String body) { }

    @BeforeEach void reset() throws Exception {
        action.set(w->EMPTY);server.clearRequests();drainReplies();flag(true,"all");
        jdbc.update("update feature_flag set enabled=false,audience='developers' where key='analogy'");
        jdbc.update("update feature_flag set enabled=true where key='graph_v2'");
    }

    // ---- 저장과 조회 ----

    @Test void 게시한_카드가_계약_예시의_모양으로_조회되고_결론_카드_뒤에_온다() throws Exception {
        UUID net=topic("네트워크"),web=topic("웹");
        N a=newNote("재시도 정책",net,A_BODY),b=newNote("HTTP 메서드",web,B_BODY);
        String jobId=analyze(a.id(),w->List.of(result(w,List.of(a.id(),b.id()),"결론1")),List.of(card(a,A_QUOTE,b,B_QUOTE,CONCLUSION,SOURCE,"derived",List.of(),pair("p1"))));

        JsonNode job=job(jobId);
        // 켜진 계정의 완료한 작업에는 연결형 카드 실행이 줄에 들어가 linkStatus가 온다(이 시험은 worker를 돌리지 않아 대기 중이다).
        assertEquals(List.of("id","noteId","status","outcome","recommendations","linkStatus","createdAt","completedAt"),fields(job));
        assertEquals("pending",job.path("linkStatus").asString());
        assertEquals("RECOMMENDED",job.path("outcome").asString());
        JsonNode cards=job.path("recommendations");
        assertEquals(List.of("conclusion","link"),cards.valueStream().map(c->c.path("kind").asString()).toList());
        assertEquals(List.of("id","revision","freshness","evidenceA","evidenceB","externalKnowledge","conclusion","relatedKeywords","kind"),fields(cards.get(0)));

        JsonNode card=cards.get(1);
        assertEquals(CARD_FIELDS,fields(card));
        assertEquals(1,card.path("revision").asInt());assertEquals("current",card.path("freshness").asString());assertEquals(CONCLUSION,card.path("conclusion").asString());
        assertTrue(card.path("relatedKeywords").isArray());assertTrue(card.path("relatedKeywords").isEmpty());
        assertEquals(List.of("noteId","noteTitle","noteVersion","startOffset","endOffset","quote"),fields(card.path("evidenceA")));
        assertEquals(a.id().toString(),card.path("evidenceA").path("noteId").asString());assertEquals("재시도 정책",card.path("evidenceA").path("noteTitle").asString());
        assertEquals(0,card.path("evidenceA").path("noteVersion").asInt());assertEquals(A_QUOTE,card.path("evidenceA").path("quote").asString());
        assertEquals(A_BODY.indexOf(A_QUOTE),card.path("evidenceA").path("startOffset").asInt());assertEquals(A_BODY.indexOf(A_QUOTE)+A_QUOTE.length(),card.path("evidenceA").path("endOffset").asInt());
        assertEquals(b.id().toString(),card.path("evidenceB").path("noteId").asString());assertEquals("HTTP 메서드",card.path("evidenceB").path("noteTitle").asString());
        assertEquals(B_QUOTE,card.path("evidenceB").path("quote").asString());
        assertEquals(List.of("summary","sourceUrl"),fields(card.path("externalKnowledge")));
        assertEquals(SOURCE.summary(),card.path("externalKnowledge").path("summary").asString());assertEquals(SOURCE.url(),card.path("externalKnowledge").path("sourceUrl").asString());
        assertEquals(mapper.readTree("{\"reach\":\"derived\",\"warnings\":[]}"),card.path("link"));

        // 저장 행: 결과 하나·카드 행 하나·첫 출처 하나. 근거는 analysis_result_evidence에 넣지 않는다.
        var row=jdbc.queryForMap("select kind,conclusion,derivation_status,soundness,review_status,recommendation_revision,claim_id from analysis_result where kind='link' and user_id=?",userId);
        assertEquals("conclusion",row.get("derivation_status"));assertEquals("sound",row.get("soundness"));assertEquals("unreviewed",row.get("review_status"));
        assertEquals(card.path("id").asString(),row.get("claim_id").toString());
        assertEquals("derived|[]|"+pair("p1"),jdbc.queryForObject("select l.reach||'|'||l.warnings::text||'|'||l.pair_fingerprint from analysis_link l where l.user_id=?",String.class,userId));
        assertEquals("found",jdbc.queryForObject("select k.status from recommendation_external_knowledge k join analysis_result r on r.id=k.result_id where r.kind='link' and r.user_id=?",String.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result_evidence e join analysis_result r on r.id=e.result_id where r.kind='link' and r.user_id=?",Integer.class,userId));

        // 목록: 두 종류가 한 순서로 오고 kind가 모두 붙는다. 링크 카드에는 checkRank가 없다.
        JsonNode list=json(call("GET","/api/recommendations",null).andExpect(status().isOk())).path("recommendations");
        assertEquals(2,list.size());
        JsonNode item=list.valueStream().filter(c->"link".equals(c.path("kind").asString())).findFirst().orElseThrow();
        assertEquals(List.of("id","revision","freshness","evidenceA","evidenceB","externalKnowledge","conclusion","relatedKeywords","status","topicA","topicB","createdAt","answeredSameNotes","kind","link"),fields(item));
        assertEquals("pending",item.path("status").asString());assertEquals(net.toString(),item.path("topicA").path("id").asString());assertEquals(web.toString(),item.path("topicB").path("id").asString());
        assertEquals(card.path("id"),item.path("id"));assertEquals(card.path("link"),item.path("link"));assertEquals(card.path("externalKnowledge"),item.path("externalKnowledge"));
        assertEquals("conclusion",list.valueStream().filter(c->!"link".equals(c.path("kind").asString())).findFirst().orElseThrow().path("kind").asString());

        // 기능 목록: 켜진 계정에만 linkCardsEnabled가 온다
        assertTrue(json(call("GET","/api/features",null)).path("linkCardsEnabled").asBoolean());
        assertFalse(json(call("GET","/api/features",null)).has("analogyEnabled"));
    }

    @Test void 상대_노트에서_분석한_작업은_A_B를_돌려_주고_경고는_겹치지_않게_준다() throws Exception {
        N a=newNote("재시도 정책",null,A_BODY),b=newNote("HTTP 메서드",null,B_BODY);
        analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,CONCLUSION,SOURCE,"extended",List.of("note_may_be_wrong","conclusion_may_be_wrong","note_may_be_wrong"),pair("w1"))));
        String other=analyze(b.id(),null,List.of());
        JsonNode flipped=job(other).path("recommendations").get(0);
        assertEquals(CARD_FIELDS,fields(flipped));
        assertEquals(b.id().toString(),flipped.path("evidenceA").path("noteId").asString());assertEquals(B_QUOTE,flipped.path("evidenceA").path("quote").asString());
        assertEquals(a.id().toString(),flipped.path("evidenceB").path("noteId").asString());
        assertEquals(SOURCE.url(),flipped.path("externalKnowledge").path("sourceUrl").asString());
        assertEquals(mapper.readTree("{\"reach\":\"extended\",\"warnings\":[\"note_may_be_wrong\",\"conclusion_may_be_wrong\"]}"),flipped.path("link"));
        // 목록은 가장 새 결과를 낸 작업의 요청 노트가 A다
        assertEquals(a.id().toString(),json(call("GET","/api/recommendations",null)).path("recommendations").get(0).path("evidenceA").path("noteId").asString());
    }

    @Test void 같은_쌍을_다시_게시하면_id를_유지하고_내용이_바뀔_때만_revision이_오르며_결론이_바뀌면_새_카드다() throws Exception {
        N a=newNote("재시도 정책",null,A_BODY),b=newNote("HTTP 메서드",null,B_BODY);
        var first=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION,SOURCE,"derived",List.of(),pair("r1"));
        String jobId=analyze(a.id(),null,List.of(first));
        JsonNode one=linkCards(a.id()).get(0);String id=one.path("id").asString();
        // 같은 작업에 같은 카드를 다시 게시해도 행은 하나다
        publisher.publish(userId,UUID.fromString(jobId),List.of(first,first));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where kind='link' and user_id=?",Integer.class,userId));

        analyze(a.id(),null,List.of(first));
        assertEquals(id,linkCards(a.id()).get(0).path("id").asString());assertEquals(1,linkCards(a.id()).get(0).path("revision").asInt());
        // 확인 결과가 바뀌면 같은 카드의 revision이 오른다
        analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,CONCLUSION,SOURCE,"hop",List.of("note_may_be_wrong"),pair("r1"))));
        JsonNode changed=linkCards(a.id()).get(0);
        assertEquals(id,changed.path("id").asString());assertEquals(2,changed.path("revision").asInt());assertEquals("hop",changed.path("link").path("reach").asString());
        // 상대 노트의 작업으로 게시한(a·b가 바뀐) 같은 쌍·같은 결론도 같은 카드다
        analyze(b.id(),null,List.of(card(b,B_QUOTE,a,A_QUOTE,CONCLUSION,SOURCE,"hop",List.of("note_may_be_wrong"),pair("r1"))));
        assertEquals(id,linkCards(b.id()).get(0).path("id").asString());assertEquals(2,linkCards(b.id()).get(0).path("revision").asInt());
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        // 결론 문장이 바뀌면 새 카드다(대소문자와 공백만 다르면 같은 카드)
        analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,"  "+CONCLUSION.replace("PUT","put")+" ",SOURCE,"derived",List.of(),pair("r1"))));
        analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+" 다시 쓴 문장",SOURCE,"derived",List.of(),pair("r1"))));
        List<String> ids=json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().map(c->c.path("id").asString()).toList();
        assertEquals(2,ids.size());assertTrue(ids.contains(id));
        // 같은 노트 쌍의 새 결론 추천과 합쳐지지 않는다
        analyze(a.id(),w->List.of(result(w,List.of(a.id(),b.id()),CONCLUSION)),List.of());
        assertEquals(3,json(call("GET","/api/recommendations",null)).path("recommendations").size());
    }

    @Test void 작업에는_연결형_카드를_가장_새_것부터_세_장_주고_목록은_모두_준다() throws Exception {
        N a=newNote("재시도 정책",null,A_BODY);
        for(int i=0;i<4;i++) {
            N b=newNote("상대 "+i,null,B_BODY);
            analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,"결론 "+i,SOURCE,"extended",List.of(),pair("c"+i))));
        }
        N s=newNote("다른 노트",null,B_BODY);
        String last=analyze(a.id(),w->{ var out=new ArrayList<JsonNode>();for(int i=0;i<6;i++) out.add(result(w,List.of(a.id(),s.id()),"새 결론"+i));return out; },List.of());
        JsonNode cards=job(last).path("recommendations");
        assertEquals(List.of("conclusion","conclusion","conclusion","conclusion","conclusion","link","link","link"),cards.valueStream().map(c->c.path("kind").asString()).toList());
        assertEquals(List.of("결론 3","결론 2","결론 1"),cards.valueStream().skip(5).map(c->c.path("conclusion").asString()).toList());
        assertEquals(10,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        // 연결형 카드만 있는 작업도 RECOMMENDED다
        N c=newNote("세 번째",null,A_BODY),d=newNote("네 번째",null,B_BODY);
        String only=analyze(c.id(),null,List.of(card(c,A_QUOTE,d,B_QUOTE,CONCLUSION,SOURCE,"derived",List.of(),pair("only"))));
        assertEquals("RECOMMENDED",job(only).path("outcome").asString());
    }

    @Test void 저장할_수_없는_카드와_작업의_노트가_아닌_카드는_건너뛰고_다른_사용자의_작업에는_쓰지_않는다() throws Exception {
        N a=newNote("재시도 정책",null,A_BODY),b=newNote("HTTP 메서드",null,B_BODY),c=newNote("다른 노트",null,B_BODY);
        var good=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION,SOURCE,"derived",List.of(),pair("ok"));
        var badPair=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+"1",SOURCE,"derived",List.of(),"not-hex");
        var badReach=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+"2",SOURCE,"far",List.of(),pair("x2"));
        var badWarning=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+"3",SOURCE,"derived",List.of("maybe"),pair("x3"));
        var longSummary=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+"4",new LinkCard.Source("가".repeat(301),SOURCE.url()),"derived",List.of(),pair("x4"));
        var sameNote=card(a,A_QUOTE,a,A_QUOTE,CONCLUSION+"5",SOURCE,"derived",List.of(),pair("x5"));
        var notThisJob=card(b,B_QUOTE,c,B_QUOTE,CONCLUSION+"6",SOURCE,"derived",List.of(),pair("x6"));
        var noReach=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+"9",SOURCE,null,List.of(),pair("x9"));
        var noSource=card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+"10",null,"derived",List.of(),pair("x10"));
        var missingNote=new LinkCard(side(a,A_QUOTE),new LinkCard.Side(UUID.randomUUID(),0,0,3,"없음"),CONCLUSION+"7",SOURCE,"derived",List.of(),pair("x7"));
        String jobId=analyze(a.id(),null,List.of(badPair,badReach,noReach,noSource,badWarning,longSummary,sameNote,notThisJob,missingNote,good));
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,UUID.fromString(jobId)));
        assertEquals(List.of(CONCLUSION),jdbc.queryForList("select conclusion from analysis_result where kind='link' and user_id=?",String.class,userId));
        // 다른 사용자의 이름으로 이 작업에 게시해도 아무것도 쓰지 않는다
        publisher.publish(otherId,UUID.fromString(jobId),List.of(card(a,A_QUOTE,b,B_QUOTE,CONCLUSION+"8",SOURCE,"derived",List.of(),pair("x8"))));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where kind='link' and user_id in (?,?)",Integer.class,userId,otherId));
        // 다른 사용자에게는 보이지 않는다
        assertTrue(json(call("GET","/api/recommendations",null,otherBearer)).path("recommendations").isEmpty());
        call("GET","/api/recommendation-jobs/"+jobId,null,otherBearer).andExpect(status().isNotFound());
        UUID id=UUID.fromString(linkCards(a.id()).get(0).path("id").asString());
        call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\"known\"}",otherBearer).andExpect(status().isNotFound());
        call("POST","/api/recommendations/"+id+"/chat","{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}",otherBearer).andExpect(status().isNotFound());
    }

    // ---- 근거와 답 ----

    @Test void 근거_문장이_본문에_없으면_거두고_되돌리면_다시_보이며_노트를_지우면_근거_소실이다() throws Exception {
        N a=newNote("재시도 정책",null,A_BODY),b=newNote("HTTP 메서드",null,B_BODY),c=newNote("다른 노트",null,B_BODY);
        analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,CONCLUSION,SOURCE,"derived",List.of(),pair("e1")),card(a,A_QUOTE,c,B_QUOTE,CONCLUSION+" 둘",SOURCE,"derived",List.of(),pair("e2"))));
        UUID waiting=byConclusion(CONCLUSION),answered=byConclusion(CONCLUSION+" 둘");
        feedback(answered,"confused");

        call("PUT","/api/notes/"+b.id(),mapper.writeValueAsString(Map.of("title",b.title(),"body","근거 문장이 없는 본문이다.","version",0))).andExpect(status().isOk());
        assertEquals(1,linkCards(a.id()).size());
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        JsonNode stale=json(call("POST","/api/recommendations/"+waiting+"/feedback","{\"action\":\"known\"}").andExpect(status().isConflict()));
        assertEquals("evidence_lost",stale.path("error").path("details").path("freshness").asString());
        call("PUT","/api/notes/"+b.id(),mapper.writeValueAsString(Map.of("title",b.title(),"body",B_BODY,"version",1))).andExpect(status().isOk());
        assertEquals(2,linkCards(a.id()).size());

        // 다른 쪽 노트를 지우면 b_note_id만 비고 답한 카드는 그래프에 근거 소실로만 센다
        call("DELETE","/api/notes/"+c.id(),null).andExpect(status().isNoContent());
        assertNull(jdbc.queryForObject("select l.b_note_id from analysis_link l join analysis_result r on r.id=l.result_id where r.claim_id=?",UUID.class,answered));
        JsonNode graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(1,graph.path("summary").path("evidenceLost").asInt());assertTrue(graph.path("bridges").isEmpty());assertEquals(1,graph.path("summary").path("pending").asInt());
        call("POST","/api/recommendations/"+answered+"/chat","{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}").andExpect(status().isNotFound());
        // 지금 노트를 지우면 그 작업의 카드도 함께 지워진다
        call("DELETE","/api/notes/"+a.id(),null).andExpect(status().isNoContent());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result where kind='link' and user_id=?",Integer.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_link where user_id=?",Integer.class,userId));
    }

    @Test void 답하기는_세_가지이고_검토_이벤트를_만들지_않으며_최종_답의_쌍_지문만_돌려준다() throws Exception {
        N a=newNote("재시도 정책",null,A_BODY),b=newNote("HTTP 메서드",null,B_BODY);
        analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,"이해",SOURCE,"derived",List.of(),pair("u")),card(a,A_QUOTE,b,B_QUOTE,"앎",SOURCE,"derived",List.of(),pair("k")),
                card(a,A_QUOTE,b,B_QUOTE,"모름",SOURCE,"derived",List.of(),pair("c")),card(a,A_QUOTE,b,B_QUOTE,"대기",SOURCE,"derived",List.of(),pair("w"))));
        UUID understood=byConclusion("이해"),known=byConclusion("앎"),confused=byConclusion("모름");
        assertEquals("204/204/409",feedbackStatus(understood,"understood")+"/"+feedbackStatus(understood,"understood")+"/"+feedbackStatus(understood,"known"));
        assertEquals(204,feedbackStatus(known,"known"));
        assertEquals(204,feedbackStatus(confused,"confused"));assertEquals(204,feedbackStatus(confused,"confused"));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_review_event where user_id=?",Integer.class,userId));
        assertEquals("unreviewed",jdbc.queryForObject("select review_status from analysis_result where claim_id=?",String.class,understood));
        // 이해가 안 됨은 목록에 남는다
        Map<String,String> statuses=new LinkedHashMap<>();
        for(JsonNode c:json(call("GET","/api/recommendations",null)).path("recommendations")) statuses.put(c.path("conclusion").asString(),c.path("status").asString());
        assertEquals(Map.of("모름","confused","대기","pending"),statuses);
        assertEquals(Set.of(pair("u"),pair("k")),publisher.answeredPairFingerprints(userId));
        assertTrue(publisher.answeredPairFingerprints(otherId).isEmpty());
        // 같은 노트 쌍의 최종 답 수는 같은 종류끼리 센다
        assertEquals(2,json(call("GET","/api/recommendations",null)).path("recommendations").get(0).path("answeredSameNotes").asInt());
        // 후보·검토 API는 이 카드를 모른다
        assertTrue(json(call("GET","/api/reviews",null)).path("reviews").isEmpty());
        assertTrue(json(call("GET","/api/candidates?view=history&limit=5",null)).path("results").isEmpty());
        UUID resultId=jdbc.queryForObject("select id from analysis_result where claim_id=?",UUID.class,known);
        call("GET","/api/candidates/"+resultId,null).andExpect(status().isNotFound());
        call("POST","/api/recommendations/"+UUID.randomUUID()+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNotFound());
    }

    @Test void 그래프_v2는_답한_카드를_kind_link와_link로_주고_답_대기는_함께_센다() throws Exception {
        UUID net=topic("네트워크"),web=topic("웹"),db=topic("데이터베이스");
        N a=newNote("재시도 정책",net,A_BODY),b=newNote("HTTP 메서드",web,B_BODY),c=newNote("인덱스",db,"B+트리 인덱스는 범위 검색이 빠르다.");
        analyze(a.id(),w->List.of(result(w,List.of(a.id(),c.id()),"새 결론 이해")),List.of(card(a,A_QUOTE,b,B_QUOTE,"연결 이해",SOURCE,"hop",List.of("conclusion_may_be_wrong"),pair("g1")),
                card(a,A_QUOTE,b,B_QUOTE,"연결 대기",SOURCE,"derived",List.of(),pair("g2"))));
        feedback(byConclusion("연결 이해"),"understood");feedback(byConclusion("새 결론 이해"),"understood");
        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()));
        JsonNode bridges=graph.path("bridges");assertEquals(2,bridges.size());
        JsonNode link=bridges.valueStream().filter(x->"link".equals(x.path("kind").asString())).findFirst().orElseThrow();
        JsonNode conclusion=bridges.valueStream().filter(x->"conclusion".equals(x.path("kind").asString())).findFirst().orElseThrow();
        assertEquals(List.of("id","revision","status","answeredAt","conclusion","relatedKeywords","a","b","externalKnowledge","crossTopic","evidenceLost","kind","link"),fields(link));
        assertEquals(List.of("id","revision","status","answeredAt","conclusion","relatedKeywords","a","b","externalKnowledge","crossTopic","evidenceLost","kind"),fields(conclusion));
        assertEquals("understood",link.path("status").asString());assertEquals("연결 이해",link.path("conclusion").asString());assertTrue(link.path("relatedKeywords").isEmpty());
        assertEquals(SOURCE.url(),link.path("externalKnowledge").path("sourceUrl").asString());assertTrue(link.path("crossTopic").asBoolean());assertFalse(link.path("evidenceLost").asBoolean());
        assertEquals(mapper.readTree("{\"reach\":\"hop\",\"warnings\":[\"conclusion_may_be_wrong\"]}"),link.path("link"));
        assertEquals(net.toString(),link.path("a").path("topic").path("id").asString());assertEquals(A_QUOTE,link.path("a").path("evidence").path("quote").asString());
        assertEquals(web.toString(),link.path("b").path("topic").path("id").asString());
        assertEquals(2,graph.path("summary").path("understood").asInt());assertEquals(1,graph.path("summary").path("pending").asInt());
    }

    @Test void 챗봇은_같은_경로로_결론과_두_문장과_첫_출처를_배경_자료로_보낸다() throws Exception {
        N a=newNote("재시도 정책",null,A_BODY),b=newNote("HTTP 메서드",null,B_BODY);
        analyze(a.id(),null,List.of(card(a,A_QUOTE,b,B_QUOTE,CONCLUSION,SOURCE,"derived",List.of("note_may_be_wrong"),pair("h1"))));
        UUID id=byConclusion(CONCLUSION);
        server.enqueue(new ScriptedAiServer.Reply(200,"event: start\ndata: {}\n\nevent: delta\ndata: {\"text\":\"쉽게 말하면\"}\n\nevent: done\ndata: {\"stopReason\":\"end_turn\"}\n\n",Map.of("Content-Type","text/event-stream")));
        String conversation=UUID.randomUUID().toString();
        var started=call("POST","/api/recommendations/"+id+"/chat","{\"conversationId\":\""+conversation+"\",\"messages\":[{\"role\":\"user\",\"content\":\"무슨 뜻이야?\"}]}").andReturn();
        assertTrue(started.getRequest().isAsyncStarted(),started.getResponse().getStatus()+" "+started.getResponse().getContentAsString(StandardCharsets.UTF_8));
        started.getAsyncResult(10000);
        JsonNode knowledge=mapper.readTree(chatRequest(conversation).body()).path("knowledge");
        assertEquals(List.of("newKeyword","conclusion","evidence","external"),fields(knowledge));
        assertEquals("재시도 정책 ↔ HTTP 메서드",knowledge.path("newKeyword").asString());
        assertEquals(CONCLUSION,knowledge.path("conclusion").asString());
        assertEquals(mapper.readTree("[{\"label\":\"A\",\"keyword\":\"\",\"note\":\"재시도 정책\",\"text\":\""+A_QUOTE+"\"},{\"label\":\"B\",\"keyword\":\"\",\"note\":\"HTTP 메서드\",\"text\":\""+B_QUOTE+"\"}]"),
                knowledge.path("evidence"));
        assertEquals(mapper.readTree("[{\"url\":\""+SOURCE.url()+"\",\"quote\":\""+SOURCE.summary()+"\"}]"),knowledge.path("external"));
    }

    // ---- 꺼진 계정 = 지금과 같음 ----

    @Test void 꺼진_계정의_응답은_연결형_카드_행이_없을_때와_글자_그대로_같다() throws Exception {
        UUID net=topic("네트워크"),web=topic("웹"),db=topic("데이터베이스");
        N a=newNote("재시도 정책",net,A_BODY),b=newNote("HTTP 메서드",web,B_BODY),c=newNote("인덱스",db,"B+트리 인덱스는 범위 검색이 빠르다."),d=newNote("메모",null,B_BODY);
        flag(false,"developers");
        String aJob=analyze(a.id(),w->List.of(result(w,List.of(a.id(),c.id()),"결론 이해"),result(w,List.of(a.id(),c.id()),"결론 대기"),result(w,List.of(a.id(),b.id()),"결론 앎")),List.of());
        String bJob=analyze(b.id(),null,List.of());
        UUID understood=byConclusion("결론 이해"),known=byConclusion("결론 앎");
        feedback(understood,"understood");feedback(known,"known");
        UUID conclusionResult=jdbc.queryForObject("select id from analysis_result where claim_id=?",UUID.class,understood);

        Map<String,String> baseline=snapshot(aJob,bJob,b.id(),conclusionResult);
        assertTrue(baseline.get("job").contains("결론 대기"));
        // 기준도 새 코드가 만든다. 꺼진 계정의 응답에는 이 기능의 필드가 값이 null로라도 들어 있으면 안 된다.
        for(var entry:baseline.entrySet()) for(String field:List.of("\"kind\"","\"link\"","\"linkCardsEnabled\""))
            assertFalse(entry.getValue().contains(field),entry.getKey()+"에 "+field+"가 있다");

        // 연결형 카드와 그에 대한 답을 만든다(켠 상태에서). 카드는 d의 작업에서 만든다: a·b의 작업을 다시 돌리면
        // 이전 결과의 freshness가 stale로 바뀌어 연결형 카드와 상관없이 응답이 달라진다.
        flag(true,"all");
        String dJob=analyze(d.id(),null,List.of(card(d,B_QUOTE,a,A_QUOTE,"연결 이해",SOURCE,"derived",List.of(),pair("z1")),card(d,B_QUOTE,a,A_QUOTE,"연결 앎",SOURCE,"hop",List.of(),pair("z2")),
                card(d,B_QUOTE,b,B_QUOTE,"연결 모름",SOURCE,"extended",List.of("note_may_be_wrong"),pair("z3")),card(d,B_QUOTE,a,A_QUOTE,"연결 대기",SOURCE,"extended",List.of(),pair("z4"))));
        UUID linkUnderstood=byConclusion("연결 이해"),linkKnown=byConclusion("연결 앎"),linkConfused=byConclusion("연결 모름");
        feedback(linkUnderstood,"understood");feedback(linkKnown,"known");feedback(linkConfused,"confused");
        assertEquals(4,jdbc.queryForObject("select count(*) from analysis_result where kind='link' and user_id=?",Integer.class,userId));
        assertNotEquals(baseline.get("list"),text(call("GET","/api/recommendations",null)));
        assertNotEquals(baseline.get("graph"),text(call("GET","/api/graph/bridges",null)));
        assertNotEquals(baseline.get("features"),text(call("GET","/api/features",null)));

        // 꺼짐(enabled=false)과 개발자 계정만 단계의 일반 계정은 모두 baseline과 같다
        for(boolean enabled:new boolean[] {false,true}) {
            flag(enabled,"developers");
            assertSameBodies(baseline,snapshot(aJob,bJob,b.id(),conclusionResult),"enabled="+enabled);
            var ids=new ArrayList<UUID>(List.of(linkUnderstood,linkKnown,linkConfused));
            ids.addAll(jdbc.queryForList("select distinct recommendation_id from analysis_result where kind='link' and user_id=?",UUID.class,userId));
            for(UUID id:ids) {
                call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNotFound());
                call("POST","/api/recommendations/"+id+"/chat","{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}").andExpect(status().isNotFound());
            }
            for(UUID resultId:jdbc.queryForList("select id from analysis_result where kind='link' and user_id=?",UUID.class,userId))
                call("GET","/api/candidates/"+resultId,null).andExpect(status().isNotFound());
            JsonNode dOff=job(dJob);assertEquals("NO_RECOMMENDATIONS",dOff.path("outcome").asString());assertTrue(dOff.path("recommendations").isEmpty());
        }
        // 개발자 단계에서는 개발자 계정에만 보인다
        jdbc.update("update app_user set email='dev@example.com' where id=?",userId);
        try {
            assertNotEquals(baseline.get("list"),text(call("GET","/api/recommendations",null)));
            assertTrue(json(call("GET","/api/features",null)).path("linkCardsEnabled").asBoolean());
        } finally { jdbc.update("update app_user set email='fixture@example.com' where id=?",userId); }
        assertSameBodies(baseline,snapshot(aJob,bJob,b.id(),conclusionResult),"restored");
        // 저장된 행은 지우지 않는다
        assertEquals(4,jdbc.queryForObject("select count(*) from analysis_result where kind='link' and user_id=?",Integer.class,userId));
    }

    // ---- 보조 ----

    private Map<String,String> snapshot(String aJob,String bJob,UUID b,UUID conclusionResult) throws Exception {
        var out=new LinkedHashMap<String,String>();
        out.put("job",text(call("GET","/api/recommendation-jobs/"+aJob,null)));
        out.put("otherJob",text(call("GET","/api/recommendation-jobs/"+bJob,null)));
        out.put("list",text(call("GET","/api/recommendations",null)));
        out.put("graph",text(call("GET","/api/graph/bridges",null)));
        out.put("history",text(call("GET","/api/candidates?view=history&limit=5",null)));
        out.put("candidates",text(call("GET","/api/candidates",null)));
        out.put("candidate",text(call("GET","/api/candidates/"+conclusionResult,null)));
        out.put("reviews",text(call("GET","/api/reviews",null)));
        out.put("features",text(call("GET","/api/features",null)));
        out.put("mcpJob",callTool("get_recommendations",Map.of("jobId",aJob)).toString());
        out.put("mcpNote",callTool("get_recommendations",Map.of("noteId",b.toString())).toString());
        return out;
    }
    private static void assertSameBodies(Map<String,String> expected,Map<String,String> actual,String label) {
        assertEquals(expected.keySet(),actual.keySet());
        for(String key:expected.keySet()) {
            String x=expected.get(key),y=actual.get(key);
            if(x.equals(y)) continue;
            int at=0;while(at<x.length() && at<y.length() && x.charAt(at)==y.charAt(at)) at++;
            fail(label+" "+key+" differs at "+at+": expected ..."+x.substring(Math.max(0,at-80),Math.min(x.length(),at+160))+" but was ..."+y.substring(Math.max(0,at-80),Math.min(y.length(),at+160)));
        }
    }
    private String text(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        var response=result.andReturn().getResponse();
        return response.getStatus()+" "+response.getContentAsString(StandardCharsets.UTF_8);
    }
    /** 앞 시험이 쓰지 않고 남긴 대본 응답이 다음 시험의 요청에 쓰이지 않게 비운다. */
    private static void drainReplies() throws Exception {
        var field=ScriptedAiServer.class.getDeclaredField("replies");field.setAccessible(true);
        ((java.util.Collection<?>)field.get(server)).clear();
    }
    private void flag(boolean enabled,String audience) { jdbc.update("update feature_flag set enabled=?,audience=? where key='link_cards'",enabled,audience); }
    private N newNote(String title,UUID topic,String body) throws Exception {
        UUID id=note(title,topic,body);
        return new N(id,title,jdbc.queryForObject("select body from note where id=?",String.class,id));
    }
    private static String pair(String key) { return AiResponseValidator.hash("link-pair-fixture:"+key); }
    private static LinkCard.Side side(N n,String quote) {
        int start=n.body().indexOf(quote);
        return new LinkCard.Side(n.id(),0,Math.max(start,0),Math.max(start,0)+quote.length(),quote);
    }
    private static LinkCard card(N a,String aQuote,N b,String bQuote,String conclusion,LinkCard.Source source,String reach,List<String> warnings,String pair) {
        return new LinkCard(side(a,aQuote),side(b,bQuote),conclusion,source,reach,warnings,pair);
    }
    /** 추천 작업을 접수하고 claim해서 새 결론 결과와 함께 끝낸 뒤, 실행 흐름처럼 그 작업의 결과로 연결형 카드를 게시한다. */
    private String analyze(UUID note,Function<Work,List<JsonNode>> conclusions,List<LinkCard> cards) throws Exception {
        ready();
        String job=json(call("POST","/api/notes/"+note+"/recommendation-jobs",null).andExpect(status().isAccepted())).path("id").asString();
        Work claimed=work.claim();assertEquals(UUID.fromString(job),claimed.id());
        work.complete(claimed,new PipelineOutput(List.of(),List.of(),conclusions==null?List.of():conclusions.apply(claimed)));
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,UUID.fromString(job)));
        publisher.publish(userId,UUID.fromString(job),cards);
        return job;
    }
    private JsonNode job(String id) throws Exception { return json(call("GET","/api/recommendation-jobs/"+id,null).andExpect(status().isOk())); }
    /** 이 노트의 가장 최근 작업이 보여 주는 연결형 카드. */
    private List<JsonNode> linkCards(UUID note) throws Exception {
        String jobId=jdbc.queryForObject("select id from analysis_job where note_id=? order by created_at desc,id desc limit 1",String.class,note);
        return job(jobId).path("recommendations").valueStream().filter(c->"link".equals(c.path("kind").asString())).toList();
    }
    private UUID byConclusion(String conclusion) throws Exception {
        return UUID.fromString(json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(c->conclusion.equals(c.path("conclusion").asString())).findFirst().orElseThrow().path("id").asString());
    }
    private void feedback(UUID id,String action) throws Exception { assertEquals(204,feedbackStatus(id,action)); }
    private int feedbackStatus(UUID id,String action) throws Exception { return call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\""+action+"\"}").andReturn().getResponse().getStatus(); }
    private static List<String> fields(JsonNode node) { var out=new ArrayList<String>();node.propertyNames().forEach(out::add);return out; }
    private ScriptedAiServer.RecordedRequest chatRequest(String conversation) throws InterruptedException {
        while(true) { var request=server.takeRequest(java.time.Duration.ofSeconds(5));if(request.path().endsWith("/chat") && new String(request.body(),StandardCharsets.UTF_8).contains(conversation)) return request; }
    }
    private void ready() { server.enqueue(new ScriptedAiServer.Reply(200,"{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"fixture\"]}",Map.of())); }
    private ObjectNode result(Work job,List<UUID> noteIds,String conclusion) {
        ObjectNode r=mapper.createObjectNode();UUID id=UUID.randomUUID();r.put("id",id.toString());r.put("ref",id.toString());r.put("identitySha256",AiResponseValidator.hash(id.toString()));r.put("kind","graph");r.put("conclusion",conclusion);r.putArray("conditions");r.putArray("trace");
        ObjectNode detail=r.putObject("detail");detail.put("hypothesis",false);var concepts=detail.putObject("path").putArray("concepts");
        for(String label:List.of("재시도","멱등성",conclusion)) concepts.addObject().put("conceptId",UUID.randomUUID().toString()).put("label",label);
        r.put("derivationStatus","conclusion");r.put("soundness","sound");r.putArray("dependsOn");
        var novelty=r.putArray("noveltyNoteIds");var evidence=r.putArray("evidence");
        for(UUID note:noteIds) {
            JsonNode doc=job.documents().stream().filter(d->d.path("noteId").asString().equals(note.toString())).findFirst().orElseThrow();
            novelty.add(note.toString());var e=evidence.addObject();e.set("snapshotId",doc.path("snapshotId"));e.put("claimRef","c"+noteIds.indexOf(note));e.put("startOffset",0);e.put("endOffset",doc.path("body").asString().length());e.put("quote",doc.path("body").asString());
        }
        return r;
    }
}
