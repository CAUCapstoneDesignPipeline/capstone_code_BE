package com.example.capstone.analysis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.repository.AcceptedKnowledgeRepository;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.mcp.McpIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 비슷한 개념 카드의 저장(AnalogyResultRepository)과 조회(#207, docs #55). 작업 게시와 같은 경로(AnalysisWorkService.complete)로 결과를 만들고
 * 추천 작업·목록·답하기·챗봇·그래프 v2가 계약의 모양으로 돌려주는지, 꺼진 계정의 응답이 그 행이 없을 때와 글자 그대로 같은지 본다.
 */
@SpringBootTest(properties={"capstone.ai.execution.readiness-cache=0s","capstone.ai.enabled=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.required-profiles=fixture","capstone.ai.execution.worker-enabled=false","capstone.ai.external-knowledge.enabled=true",
        "capstone.mcp.enabled=true","capstone.mcp.write-enabled=true","capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(AnalogyReadIntegrationTest.PipelineConfig.class)
class AnalogyReadIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server=server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only",2097152); } catch(Exception e) { throw new IllegalStateException(); } }
    static final PipelineOutput EMPTY=new PipelineOutput(List.of(),List.of(),List.of());
    static final AtomicReference<Function<Work,PipelineOutput>> action=new AtomicReference<>(work->EMPTY);
    @TestConfiguration static class PipelineConfig { @Bean @Primary AnalysisPipeline pipeline() { return work->action.get().apply(work); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url",()->server.baseUri().toString());p.add("capstone.ai.client.service-token",()->"synthetic-token-only");
    }
    static final String E_BODY="# 이더넷\n\n여러 노드가 버스 하나를 함께 쓴다. 프레임 길이를 1500바이트로 제한하고 충돌하면 다시 보낸다.\n";
    static final String S_BODY="# CPU 스케줄링\n\nFCFS에서는 먼저 온 프로세스가 끝날 때까지 CPU를 쓴다. time quantum이 끝나면 실행 중인 프로세스를 선점하고 다음 프로세스에 넘긴다.\n";
    static final String E1="여러 노드가 버스 하나를 함께 쓴다.",E2="프레임 길이를 1500바이트로 제한하고";
    static final String S1="FCFS에서는 먼저 온 프로세스가 끝날 때까지 CPU를 쓴다.",S2="time quantum이 끝나면 실행 중인 프로세스를 선점하고";
    static final String IDEA="먼저 자원을 잡은 쪽이 계속 쓰지 못하도록 한 번에 쓸 수 있는 양에 상한을 두고, 상한에 닿으면 다른 쪽에 기회를 준다.";
    static final String DIFFERENCE="Round Robin은 ready queue의 다음 프로세스에 CPU를 주지만, 이더넷은 프레임 하나를 보낸 뒤 모든 노드가 다시 경쟁한다.";

    @Autowired AnalysisWorkService work;
    @Autowired AnalogyResultRepository analogyResults;
    @Autowired AcceptedKnowledgeRepository acceptedKnowledge;
    @Autowired TransactionTemplate tx;

    record N(UUID id,String title,String body) { }

    @BeforeEach void reset() throws Exception {
        action.set(w->EMPTY);server.clearRequests();drainReplies();flag(true,"all");
        jdbc.update("update feature_flag set enabled=true where key='graph_v2'");
    }

    // ---- 저장과 조회 ----

    @Test void 저장한_카드가_계약의_모양으로_조회되고_결론_다섯_장_뒤에_온다() throws Exception {
        UUID net=topic("네트워크"),os=topic("운영체제");
        N e=newNote("이더넷",net,E_BODY),s=newNote("CPU 스케줄링",os,S_BODY);
        String jobId=analyze(e.id(),List.of(card(e,s,"p1",IDEA,DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한 1500바이트",E2,s,"time quantum",S2))),
                w->List.of(result(w,List.of(e.id(),s.id()),"결론1"),result(w,List.of(e.id(),s.id()),"결론2")));

        JsonNode job=job(jobId);
        // 켜진 계정은 선택 필드 analogyStatus가 더 온다. 이 시험은 추천 worker를 돌리지 않아 실행이 대기 중이다.
        assertEquals(List.of("id","noteId","status","outcome","recommendations","analogyStatus","createdAt","completedAt"),fields(job));
        assertEquals("pending",job.path("analogyStatus").asString());
        assertEquals("RECOMMENDED",job.path("outcome").asString());
        JsonNode cards=job.path("recommendations");assertEquals(3,cards.size());
        assertEquals(List.of("conclusion","conclusion","analogy"),cards.valueStream().map(c->c.path("kind").asString()).toList());
        assertEquals(List.of("id","revision","freshness","evidenceA","evidenceB","externalKnowledge","conclusion","relatedKeywords","kind"),fields(cards.get(0)));
        assertFalse(cards.get(0).has("analogy"));

        JsonNode card=cards.get(2);
        assertEquals(List.of("id","revision","freshness","evidenceA","evidenceB","externalKnowledge","conclusion","relatedKeywords","kind","analogy"),fields(card));
        assertEquals(1,card.path("revision").asInt());assertEquals("current",card.path("freshness").asString());
        assertEquals(IDEA,card.path("conclusion").asString());assertTrue(card.path("externalKnowledge").isNull());assertTrue(card.path("relatedKeywords").isArray());assertTrue(card.path("relatedKeywords").isEmpty());
        assertEquals(List.of("noteId","noteTitle","noteVersion","startOffset","endOffset","quote"),fields(card.path("evidenceA")));
        assertEquals(e.id().toString(),card.path("evidenceA").path("noteId").asString());assertEquals("이더넷",card.path("evidenceA").path("noteTitle").asString());
        assertEquals(E1,card.path("evidenceA").path("quote").asString());assertEquals(E_BODY.indexOf(E1),card.path("evidenceA").path("startOffset").asInt());
        assertEquals(E_BODY.indexOf(E1)+E1.length(),card.path("evidenceA").path("endOffset").asInt());
        assertEquals(s.id().toString(),card.path("evidenceB").path("noteId").asString());assertEquals(S1,card.path("evidenceB").path("quote").asString());
        JsonNode analogy=card.path("analogy");
        assertEquals(List.of("idea","mappings","difference","headingPathA","headingPathB"),fields(analogy));
        assertEquals(IDEA,analogy.path("idea").asString());assertEquals(DIFFERENCE,analogy.path("difference").asString());
        assertEquals(List.of("이더넷"),strings(analogy.path("headingPathA")));assertEquals(List.of("CPU 스케줄링"),strings(analogy.path("headingPathB")));
        assertEquals(2,analogy.path("mappings").size());
        assertEquals(List.of("itemA","itemB","evidenceA","evidenceB"),fields(analogy.path("mappings").get(0)));
        assertEquals("버스",analogy.path("mappings").get(0).path("itemA").asString());assertEquals("CPU",analogy.path("mappings").get(0).path("itemB").asString());
        assertEquals(card.path("evidenceA"),analogy.path("mappings").get(0).path("evidenceA"));assertEquals(card.path("evidenceB"),analogy.path("mappings").get(0).path("evidenceB"));
        assertEquals(E2,analogy.path("mappings").get(1).path("evidenceA").path("quote").asString());assertEquals(S2,analogy.path("mappings").get(1).path("evidenceB").path("quote").asString());

        // 저장 행: 인계 문서의 "저장 조건 열" 규칙과 지문·주장
        var row=jdbc.queryForMap("select kind,conclusion,derivation_status,soundness,review_status,freshness,recommendation_revision,claim_id,detail::text d,conditions::text c,novelty_note_ids::text n from analysis_result where kind='analogy' and user_id=?",userId);
        assertEquals("analogy",row.get("kind"));assertEquals(IDEA,row.get("conclusion"));assertEquals("conclusion",row.get("derivation_status"));assertEquals("sound",row.get("soundness"));
        assertEquals("unreviewed",row.get("review_status"));assertEquals("current",row.get("freshness"));assertEquals(1,row.get("recommendation_revision"));
        assertEquals(card.path("id").asString(),row.get("claim_id").toString());
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_analogy g join analysis_result r on r.id=g.result_id where r.user_id=?",Integer.class,userId));
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_analogy_item i join analysis_result r on r.id=i.result_id where r.user_id=?",Integer.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result_evidence e join analysis_result r on r.id=e.result_id where r.user_id=? and r.kind='analogy'",Integer.class,userId));

        // 목록: 두 종류가 한 순서(가장 새 결과 순)로 오고 kind가 모두 붙는다
        JsonNode list=json(call("GET","/api/recommendations",null).andExpect(status().isOk())).path("recommendations");
        assertEquals(3,list.size());
        JsonNode item=list.valueStream().filter(c->c.path("kind").asString().equals("analogy")).findFirst().orElseThrow();
        assertEquals(List.of("id","revision","freshness","evidenceA","evidenceB","externalKnowledge","conclusion","relatedKeywords","status","topicA","topicB","createdAt","answeredSameNotes","kind","analogy"),fields(item));
        assertEquals("pending",item.path("status").asString());assertEquals(0,item.path("answeredSameNotes").asInt());
        assertEquals(net.toString(),item.path("topicA").path("id").asString());assertEquals(os.toString(),item.path("topicB").path("id").asString());
        assertEquals(card.path("id").asString(),item.path("id").asString());assertEquals(analogy,item.path("analogy"));
        assertEquals(2,list.valueStream().filter(c->c.path("kind").asString().equals("conclusion")).count());
    }

    @Test void 요청한_노트가_A가_되게_A_B와_대응_항목의_양쪽도_돌린다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY);
        analyze(e.id(),List.of(card(e,s,"p1",IDEA,DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),null);
        String otherJob=analyze(s.id(),List.of(),null);

        JsonNode flipped=job(otherJob).path("recommendations").get(0);
        assertEquals(s.id().toString(),flipped.path("evidenceA").path("noteId").asString());assertEquals(S1,flipped.path("evidenceA").path("quote").asString());
        assertEquals(e.id().toString(),flipped.path("evidenceB").path("noteId").asString());assertEquals(E1,flipped.path("evidenceB").path("quote").asString());
        JsonNode analogy=flipped.path("analogy");
        assertEquals(List.of("CPU 스케줄링"),strings(analogy.path("headingPathA")));assertEquals(List.of("이더넷"),strings(analogy.path("headingPathB")));
        assertEquals("CPU",analogy.path("mappings").get(0).path("itemA").asString());assertEquals("버스",analogy.path("mappings").get(0).path("itemB").asString());
        assertEquals(flipped.path("evidenceA"),analogy.path("mappings").get(0).path("evidenceA"));assertEquals(flipped.path("evidenceB"),analogy.path("mappings").get(0).path("evidenceB"));
        assertEquals(S2,analogy.path("mappings").get(1).path("evidenceA").path("quote").asString());
        assertEquals(IDEA,flipped.path("conclusion").asString());
        // 목록은 가장 새 결과를 낸 작업의 요청 노트가 A다
        JsonNode listed=json(call("GET","/api/recommendations",null)).path("recommendations").get(0);
        assertEquals(e.id().toString(),listed.path("evidenceA").path("noteId").asString());
    }

    @Test void 같은_지문을_다시_저장하면_카드_id가_유지되고_내용이_바뀔_때만_revision이_오른다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY);
        var items=List.of(item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2));
        analyze(e.id(),List.of(card(e,s,"p1",IDEA,DIFFERENCE,items.toArray(AnalogyCard.Item[]::new))),null);
        JsonNode first=cards(e.id()).get(0);String id=first.path("id").asString();assertEquals(1,first.path("revision").asInt());

        // 같은 내용으로 다시 저장: 같은 id·같은 revision, 결과 행은 작업마다 하나
        analyze(e.id(),List.of(card(e,s,"p1",IDEA,DIFFERENCE,items.toArray(AnalogyCard.Item[]::new))),null);
        JsonNode again=cards(e.id()).get(0);assertEquals(id,again.path("id").asString());assertEquals(1,again.path("revision").asInt());
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and claim_id=?",Integer.class,UUID.fromString(id)));
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());

        // 공통 발상 문장이 바뀌어도 id는 같고 revision이 오른다
        analyze(e.id(),List.of(card(e,s,"p1",IDEA+" 다시 쓴 문장",DIFFERENCE,items.toArray(AnalogyCard.Item[]::new))),null);
        JsonNode rewritten=cards(e.id()).get(0);assertEquals(id,rewritten.path("id").asString());assertEquals(2,rewritten.path("revision").asInt());
        assertEquals(IDEA+" 다시 쓴 문장",rewritten.path("conclusion").asString());

        // 반대쪽 노트에서 찾은 같은 문단 쌍(a·b가 뒤바뀜)도 같은 카드이고, 같은 내용이면 revision은 그대로다
        var swapped=List.of(item(s,"CPU",S1,e,"버스",E1),item(s,"time quantum",S2,e,"프레임 길이 상한",E2));
        analyze(s.id(),List.of(card(s,e,"p1",IDEA+" 다시 쓴 문장",DIFFERENCE,swapped.toArray(AnalogyCard.Item[]::new))),null);
        JsonNode fromOther=cards(s.id()).get(0);assertEquals(id,fromOther.path("id").asString());assertEquals(2,fromOther.path("revision").asInt());
        assertEquals(s.id().toString(),fromOther.path("evidenceA").path("noteId").asString());
        assertEquals(s.id(),jdbc.queryForObject("select g.a_note_id from analysis_analogy g join analysis_result r on r.id=g.result_id where r.claim_id=? order by r.created_at desc,r.id desc limit 1",UUID.class,UUID.fromString(id)));
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());

        // 근거 구간이 달라져도 revision이 오른다
        analyze(e.id(),List.of(card(e,s,"p1",IDEA+" 다시 쓴 문장",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"선점",S2))),null);
        assertEquals(3,cards(e.id()).get(0).path("revision").asInt());

        // 문단 위치가 다르면 주장은 별개로 남지만 답 대기 목록에는 노트 쌍의 대표 한 장만 나온다.
        analyze(e.id(),List.of(card(e,s,"p2",IDEA,DIFFERENCE,items.toArray(AnalogyCard.Item[]::new))),null);
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        assertEquals(2,jdbc.queryForObject("select count(distinct claim_id) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
    }

    @Test void 노트를_지우거나_근거_문장을_고치면_근거_소실로_처리한다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY),t=newNote("다른 노트",null,S_BODY);
        analyze(e.id(),List.of(card(e,s,"p1",IDEA,DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,t,"p1",IDEA+"2",DIFFERENCE,item(e,"버스",E1,t,"CPU",S1),item(e,"프레임 길이 상한",E2,t,"time quantum",S2))),null);
        assertEquals(2,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        UUID answered=cardWith(e.id(),s.id());feedback(answered,"confused");
        UUID waiting=cardWith(e.id(),t.id());
        assertEquals(2,cards(e.id()).size());

        // 근거 문장을 본문에서 지우면 답 대기 카드는 거두고(목록·작업에서 빠짐) 답을 기록할 수 없다. 문장을 되돌리면 다시 나온다.
        call("PUT","/api/notes/"+t.id(),mapper.writeValueAsString(Map.of("title",t.title(),"body","근거 문장이 모두 없는 본문이다.","version",0))).andExpect(status().isOk());
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        assertEquals(1,cards(e.id()).size());
        assertEquals(409,feedbackStatus(waiting,"known"));
        assertEquals("evidence_lost",json(call("POST","/api/recommendations/"+waiting+"/feedback","{\"action\":\"known\"}")).path("error").path("details").path("freshness").asString());
        assertEquals(0,jdbc.queryForObject("select count(*) from recommendation_feedback f join analysis_result r on r.id=f.result_id where r.claim_id=?",Integer.class,waiting));
        call("PUT","/api/notes/"+t.id(),mapper.writeValueAsString(Map.of("title",t.title(),"body",t.body(),"version",1))).andExpect(status().isOk());
        assertEquals(2,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        assertEquals(2,cards(e.id()).size());

        // 다른 쪽 노트를 지우면(삭제 보호에 걸리지 않는다) b_note_id만 NULL이 되고 행은 남는다. 답한 카드는 그래프에 근거 소실로만 센다.
        call("DELETE","/api/notes/"+s.id(),null).andExpect(status().isNoContent());
        assertNull(jdbc.queryForObject("select g.b_note_id from analysis_analogy g join analysis_result r on r.id=g.result_id where r.claim_id=?",UUID.class,answered));
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_analogy_item i join analysis_result r on r.id=i.result_id where r.claim_id=?",Integer.class,answered));
        assertEquals(1,cards(e.id()).size());
        JsonNode graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(1,graph.path("summary").path("evidenceLost").asInt());assertEquals(0,graph.path("summary").path("confused").asInt());assertTrue(graph.path("bridges").isEmpty());
        assertEquals(1,graph.path("summary").path("pending").asInt());

        // 지금 노트를 지우면 그 작업의 카드도 함께 지워진다
        call("DELETE","/api/notes/"+e.id(),null).andExpect(status().isNoContent());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_analogy where user_id=?",Integer.class,userId));
    }

    @Test void 이해가_안_됨_카드는_그래프에_남고_근거를_잃으면_근거_소실로_센다() throws Exception {
        UUID net=topic("네트워크"),os=topic("운영체제");
        N e=newNote("이더넷",net,E_BODY),s=newNote("CPU 스케줄링",os,S_BODY);
        analyze(e.id(),List.of(card(e,s,"p1",IDEA,DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),null);
        UUID id=cardWith(e.id(),s.id());feedback(id,"confused");
        JsonNode before=json(call("GET","/api/graph/bridges",null)).path("bridges");assertEquals(1,before.size());assertFalse(before.get(0).path("evidenceLost").asBoolean());
        assertEquals("confused",before.get(0).path("status").asString());
        call("PUT","/api/notes/"+s.id(),mapper.writeValueAsString(Map.of("title",s.title(),"body","근거 문장이 모두 없는 본문이다.","version",0))).andExpect(status().isOk());
        JsonNode after=json(call("GET","/api/graph/bridges",null));
        assertEquals(1,after.path("bridges").size());assertTrue(after.path("bridges").get(0).path("evidenceLost").asBoolean());assertEquals(1,after.path("summary").path("evidenceLost").asInt());
        assertTrue(cards(e.id()).isEmpty());
        assertTrue(json(call("GET","/api/recommendations",null)).path("recommendations").isEmpty());
    }

    @Test void 결론은_다섯_장_비슷한_개념은_가장_새_것부터_세_장이고_outcome은_둘을_합쳐_정한다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY);
        // 비슷한 개념 카드만 있는 작업도 RECOMMENDED다
        String only=analyze(e.id(),List.of(card(e,s,"k0",IDEA+"0",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),null);
        assertEquals("RECOMMENDED",job(only).path("outcome").asString());assertEquals(1,job(only).path("recommendations").size());
        for(int i=1;i<4;i++) {
            N other=newNote("상대 "+i,null,S_BODY);
            analyze(e.id(),List.of(scoredCard(e,other,"k"+i,IDEA+i,0.7)),null);
        }
        String last=analyze(e.id(),List.of(),w->{ var out=new ArrayList<JsonNode>();for(int i=0;i<7;i++) out.add(result(w,List.of(e.id(),s.id()),"결론"+i));return out; });
        JsonNode cards=job(last).path("recommendations");
        assertEquals(8,cards.size());
        assertEquals(List.of("conclusion","conclusion","conclusion","conclusion","conclusion","analogy","analogy","analogy"),cards.valueStream().map(c->c.path("kind").asString()).toList());
        assertEquals(List.of(IDEA+"3",IDEA+"2",IDEA+"1"),cards.valueStream().skip(5).map(c->c.path("conclusion").asString()).toList());
        // 목록은 상한 없이(500개까지) 모두 준다
        assertEquals(11,json(call("GET","/api/recommendations",null)).path("recommendations").size());
    }

    @Test void openCardCount는_답_없음과_이해가_안_됨만_남긴_카드를_세고_최종_답과_근거_소실은_세지_않는다() throws Exception {
        N n0=newNote("기준",null,E_BODY);
        N[] others=new N[7];for(int i=0;i<others.length;i++) others[i]=newNote("상대"+i,null,S_BODY);
        var cards=new ArrayList<AnalogyCard>();
        for(int i=0;i<6;i++) cards.add(card(n0,others[i],"c"+i,IDEA+i,DIFFERENCE,item(n0,"버스",E1,others[i],"CPU",S1),item(n0,"프레임 길이 상한",E2,others[i],"time quantum",S2)));
        // 기준 노트가 B쪽인 카드
        cards.add(card(others[6],n0,"c6",IDEA+6,DIFFERENCE,item(others[6],"CPU",S1,n0,"버스",E1),item(others[6],"time quantum",S2,n0,"프레임 길이 상한",E2)));
        analyze(n0.id(),cards,null);
        assertEquals(7,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));

        assertEquals(7,count(n0.id()));
        feedback(cardWith(n0.id(),others[0].id()),"understood");     // 최종 답
        feedback(cardWith(n0.id(),others[1].id()),"known");          // 최종 답
        feedback(cardWith(n0.id(),others[2].id()),"confused");       // 이해가 안 됨만: 답 대기
        assertEquals(5,count(n0.id()));
        // 근거 소실: 상대 노트의 문장을 지우면 세지 않는다
        call("PUT","/api/notes/"+others[3].id(),mapper.writeValueAsString(Map.of("title",others[3].title(),"body","근거가 없는 본문이다.","version",0))).andExpect(status().isOk());
        assertEquals(4,count(n0.id()));
        // 노트가 지워지면(b가 NULL) 세지 않는다
        call("DELETE","/api/notes/"+others[4].id(),null).andExpect(status().isNoContent());
        assertEquals(3,count(n0.id()));
        // 상대 노트에서 보면 자기가 근거인 카드만 센다. 다른 계정은 0이다.
        assertEquals(1,count(others[5].id()));assertEquals(1,count(others[6].id()));assertEquals(0,count(others[0].id()));
        assertEquals(0,count(otherId,n0.id()));
        assertEquals(0,count(userId,UUID.randomUUID()));
        // 이해가 안 됨 뒤에 최종 답을 받으면 더는 세지 않는다
        feedback(cardWith(n0.id(),others[2].id()),"understood");
        assertEquals(2,count(n0.id()));
    }

    @Test void 노트_쌍과_상대_노트_상한을_세_조회와_빈자리에_같이_적용한다() throws Exception {
        N target=newNote("상대",null,S_BODY);
        N a=newNote("원본 A",null,E_BODY),b=newNote("원본 B",null,E_BODY);
        N c=newNote("원본 C",null,E_BODY),d=newNote("원본 D",null,E_BODY);
        analyze(target.id(),List.of(scoredCard(a,target,"reverse","역방향 약한 카드",0.1)),null);
        analyze(a.id(),List.of(scoredCard(a,target,"first","동률 1",0.9),scoredCard(a,target,"second","동률 2",0.9)),null);
        analyze(b.id(),List.of(scoredCard(b,target,"b","두 번째 쌍",0.8)),null);
        analyze(c.id(),List.of(scoredCard(c,target,"c","세 번째 쌍",0.7)),null);
        String overflowJob=analyze(d.id(),List.of(scoredCard(d,target,"d","네 번째 쌍",0.6)),null);
        String targetJob=analyze(target.id(),List.of(),null);
        String winner=List.of(storedAnalogyClaim("동률 1").toString(),storedAnalogyClaim("동률 2").toString()).stream().min(String::compareTo).orElseThrow();
        Set<String> shown=Set.of(winner,storedAnalogyClaim("두 번째 쌍").toString(),storedAnalogyClaim("세 번째 쌍").toString());

        assertEquals(shown,analogyIds(json(call("GET","/api/recommendations",null)).path("recommendations")));
        assertEquals(shown,analogyIds(job(targetJob).path("recommendations")));
        assertTrue(analogyIds(job(overflowJob).path("recommendations")).isEmpty());
        JsonNode graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(3,graph.path("summary").path("pending").asInt());
        assertEquals(Set.of(a.id().toString(),b.id().toString(),c.id().toString()), otherPendingNotes(graph,target.id()));
        assertEquals(3,count(target.id()));
        assertEquals(1,count(a.id()));
        assertEquals(0,count(d.id()));

        // 목록에서 숨은 기존 카드에 남긴 답과, 이후 대표 카드에 남긴 답을 각각 보존한다.
        UUID old=storedAnalogyClaim("역방향 약한 카드");
        feedback(old,"confused");
        assertEquals(shown,analogyIds(json(call("GET","/api/recommendations",null)).path("recommendations")));
        feedback(old,"known");
        feedback(storedAnalogyClaim("두 번째 쌍"),"understood");
        graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(Set.of(a.id().toString(),c.id().toString(),d.id().toString()),otherPendingNotes(graph,target.id()));
        assertEquals(Set.of(old.toString(),storedAnalogyClaim("두 번째 쌍").toString()),analogyIds(graph.path("bridges")));
        assertEquals(3,count(target.id()));
        assertEquals(0,count(b.id()));
        assertEquals(1,count(d.id()));
        assertTrue(json(call("GET","/api/recommendations",null,otherBearer)).path("recommendations").isEmpty());
        call("GET","/api/recommendation-jobs/"+targetJob,null,otherBearer).andExpect(status().isNotFound());
    }

    // ---- 노트 쌍 대표의 되살아남 · 빈자리 · 게시 선별 (실제 SQL) ----

    @Test void 같은_노트_쌍의_카드_둘_중_높은_쪽만_보이고_최종_답을_받아야_낮은_쪽이_나온다() throws Exception {
        resurface("understood",true);
        resurface("known",true);
        resurface("confused",false);
    }

    private void resurface(String action,boolean surfaces) throws Exception {
        N x=newNote("쌍 X "+action,null,E_BODY),y=newNote("쌍 Y "+action,null,S_BODY);
        String highIdea="높은 카드 "+action,lowIdea="낮은 카드 "+action;
        String jobId=analyze(x.id(),List.of(scoredCard(x,y,"high",highIdea,0.9),scoredCard(x,y,"low",lowIdea,0.5)),null);
        UUID high=storedAnalogyClaim(highIdea),low=storedAnalogyClaim(lowIdea);
        Set<String> both=Set.of(high.toString(),low.toString());
        assertEquals(Set.of(high.toString()),visibleOf(both,json(call("GET","/api/recommendations",null)).path("recommendations")),action);
        assertEquals(Set.of(high.toString()),visibleOf(both,job(jobId).path("recommendations")),action);
        assertEquals(1,count(x.id()));assertEquals(1,count(y.id()));

        feedback(high,action);
        Set<String> expected=surfaces?Set.of(low.toString()):Set.of(high.toString());
        assertEquals(expected,visibleOf(both,json(call("GET","/api/recommendations",null)).path("recommendations")),action);
        assertEquals(expected,visibleOf(both,job(jobId).path("recommendations")),action);
        assertEquals(1,count(x.id()),action);assertEquals(1,count(y.id()),action);
    }

    @Test void available은_새_쌍은_ADD_같은_주장은_글이_바뀔_때만_REPLACE로_돌려준다() throws Exception {
        N x=newNote("빈자리 X",null,E_BODY),y=newNote("빈자리 Y",null,S_BODY),z=newNote("빈자리 Z",null,S_BODY);
        AnalogyCard stored=scoredCard(x,y,"r","대표 카드",0.8);
        analyze(x.id(),List.of(stored),null);
        // 카드가 없는 노트 쌍
        assertEquals(AnalogyResultRepository.Slot.ADD,slot(x,new AnalogyResultRepository.Pair(side(x,"n"),side(z,"n"),0.8)));
        // 이미 대표인 주장: 글이 그대로면 다시 쓰지 않고, 글이 바뀌면 같은 자리를 바꾼다
        assertNull(slot(x,new AnalogyResultRepository.Pair(stored.a(),stored.b(),0.8)));
        assertEquals(AnalogyResultRepository.Slot.REPLACE,slot(x,new AnalogyResultRepository.Pair(changed(x,"r"),stored.b(),0.8)));
        assertEquals(AnalogyResultRepository.Slot.REPLACE,slot(x,new AnalogyResultRepository.Pair(stored.a(),changed(y,"r"),0.8)));
    }

    @Test void available은_대표보다_유사도가_낮은_다른_주장은_거르고_높으면_대표를_바꾼다() throws Exception {
        N x=newNote("유사도 X",null,E_BODY),y=newNote("유사도 Y",null,S_BODY);
        analyze(x.id(),List.of(scoredCard(x,y,"r","기존 대표",0.8)),null);
        assertNull(slot(x,new AnalogyResultRepository.Pair(side(x,"q"),side(y,"q"),0.5)));
        assertEquals(AnalogyResultRepository.Slot.REPLACE,slot(x,new AnalogyResultRepository.Pair(side(x,"q"),side(y,"q"),0.95)));
    }

    @Test void available은_유사도가_같으면_주장_id가_낮은_후보만_대표를_바꾼다() throws Exception {
        N x=newNote("동률 X",null,E_BODY),y=newNote("동률 Y",null,S_BODY);
        analyze(x.id(),List.of(scoredCard(x,y,"r","동률 대표",0.7)),null);
        String representative=storedAnalogyClaim("동률 대표").toString();
        AnalogyResultRepository.Pair lower=null,higher=null;
        for(int i=0;i<64 && (lower==null || higher==null);i++) {
            var pair=new AnalogyResultRepository.Pair(side(x,"t"+i),side(y,"t"+i),0.7);
            if(pair.claim(userId).toString().compareTo(representative)<0) { if(lower==null) lower=pair; }
            else if(higher==null) higher=pair;
        }
        assertNotNull(lower);assertNotNull(higher);
        assertEquals(AnalogyResultRepository.Slot.REPLACE,slot(x,lower));
        assertNull(slot(x,higher));
    }

    @Test void available은_최종_답이_있는_주장은_거르고_이해가_안_됨만_있으면_다시_쓴다() throws Exception {
        N x=newNote("답 X",null,E_BODY),y=newNote("답 Y",null,S_BODY),u=newNote("답 U",null,S_BODY);
        AnalogyCard finalCard=scoredCard(x,y,"f","최종 답 카드",0.8),confusedCard=scoredCard(x,u,"c","이해가 안 됨 카드",0.8);
        analyze(x.id(),List.of(finalCard,confusedCard),null);
        feedback(storedAnalogyClaim("최종 답 카드"),"understood");
        feedback(storedAnalogyClaim("이해가 안 됨 카드"),"confused");
        assertNull(slot(x,new AnalogyResultRepository.Pair(changed(x,"f"),finalCard.b(),0.8)));
        assertNull(slot(x,new AnalogyResultRepository.Pair(finalCard.a(),finalCard.b(),0.8)));
        assertEquals(AnalogyResultRepository.Slot.REPLACE,slot(x,new AnalogyResultRepository.Pair(changed(x,"c"),confusedCard.b(),0.8)));
        // 최종 답을 받은 쌍은 대표가 없어져 다른 문단 쌍이 빈자리로 들어간다
        assertEquals(AnalogyResultRepository.Slot.ADD,slot(x,new AnalogyResultRepository.Pair(side(x,"g"),side(y,"g"),0.1)));
    }

    @Test void 상대_노트가_세_장을_채웠으면_후보를_거르고_fullCounterparts에_넣되_자기_쌍이_있으면_뺀다() throws Exception {
        N y=newNote("가득 Y",null,S_BODY),z=newNote("가득 Z",null,S_BODY),x=newNote("가득 X",null,E_BODY);
        N[] others=new N[3];
        for(int i=0;i<3;i++) {
            others[i]=newNote("가득 P"+i,null,E_BODY);
            analyze(others[i].id(),List.of(scoredCard(others[i],y,"k","가득 카드"+i,0.8-i*0.1)),null);
        }
        assertEquals(3,count(y.id()));
        // 다른 노트 x에서는 y에 자리가 없다. 아직 찬 상대가 아닌 z는 ADD다.
        assertNull(slot(x,new AnalogyResultRepository.Pair(side(x,"n"),side(y,"n"),0.99)));
        assertEquals(AnalogyResultRepository.Slot.ADD,slot(x,new AnalogyResultRepository.Pair(side(x,"n"),side(z,"n"),0.99)));
        assertTrue(fullCounterparts(x.id()).contains(y.id()));
        assertFalse(fullCounterparts(x.id()).contains(z.id()));
        // 세 장 가운데 하나가 이 노트의 쌍이면 그 쌍을 바꿀 수 있어 가득 찬 상대가 아니다.
        assertFalse(fullCounterparts(others[0].id()).contains(y.id()));
        assertEquals(AnalogyResultRepository.Slot.REPLACE,slot(others[0],new AnalogyResultRepository.Pair(side(others[0],"n"),side(y,"n"),0.99)));
        assertNull(slot(others[0],new AnalogyResultRepository.Pair(side(others[0],"n"),side(y,"n"),0.1)));
    }

    @Test void selectForPublish는_교체는_모두_더하기는_빈자리만큼_앞에서부터_남긴다() throws Exception {
        N n=newNote("게시 N",null,E_BODY),y1=newNote("게시 Y1",null,S_BODY),y2=newNote("게시 Y2",null,S_BODY),y3=newNote("게시 Y3",null,S_BODY),y4=newNote("게시 Y4",null,S_BODY);
        analyze(n.id(),List.of(scoredCard(n,y1,"e1","기존 1",0.5),scoredCard(n,y2,"e2","기존 2",0.6)),null);
        assertEquals(2,count(n.id()));
        AnalogyCard add1=scoredCard(n,y3,"a3","추가 1",0.7),replace=scoredCard(n,y1,"r1","교체",0.9),add2=scoredCard(n,y4,"a4","추가 2",0.7);
        List<AnalogyCard> candidates=List.of(add1,replace,add2);
        var pairs=candidates.stream().map(c->new AnalogyResultRepository.Pair(c.a(),c.b(),c.similarity())).toList();
        var slots=tx.execute(x->analogyResults.available(userId,n.id(),pairs));
        assertEquals(AnalogyResultRepository.Slot.ADD,slots.get(pairs.get(0)));
        assertEquals(AnalogyResultRepository.Slot.REPLACE,slots.get(pairs.get(1)));
        assertEquals(AnalogyResultRepository.Slot.ADD,slots.get(pairs.get(2)));
        assertEquals(List.of(add1,replace),selected(n.id(),candidates));

        // 빈자리 계산 뒤에 그 카드의 주장이 최종 답을 받으면 게시에서 뺀다.
        N m=newNote("게시 M",null,E_BODY),w=newNote("게시 W",null,S_BODY);
        AnalogyCard first=scoredCard(m,w,"q","답받을 카드",0.8);
        analyze(m.id(),List.of(first),null);
        AnalogyCard rewritten=new AnalogyCard(changed(m,"q"),first.b(),first.idea(),first.difference(),first.similarity(),first.items());
        assertEquals(List.of(rewritten),selected(m.id(),List.of(rewritten)));
        feedback(storedAnalogyClaim("답받을 카드"),"known");
        assertEquals(List.of(),selected(m.id(),List.of(rewritten)));
    }

    private AnalogyResultRepository.Slot slot(N note,AnalogyResultRepository.Pair pair) {
        return tx.execute(x->analogyResults.available(userId,note.id(),List.of(pair))).get(pair);
    }
    private Set<UUID> fullCounterparts(UUID note) { return tx.execute(x->analogyResults.fullCounterparts(userId,note)); }
    private AnalogyCard.Side changed(N n,String key) {
        return new AnalogyCard.Side(n.id(),0,List.of(n.title()),n.title()+"|"+key+"|0",AiResponseValidator.hash(n.body()+key+"바뀜"));
    }
    private List<AnalogyCard> selected(UUID note,List<AnalogyCard> cards) throws Exception {
        ready();
        String job=json(call("POST","/api/notes/"+note+"/recommendation-jobs",null).andExpect(status().isAccepted())).path("id").asString();
        Work claimed=work.claim();assertEquals(UUID.fromString(job),claimed.id());
        try { return tx.execute(x->analogyResults.selectForPublish(claimed,cards)); }
        finally { work.complete(claimed,new PipelineOutput(List.of(),List.of(),List.of())); }
    }
    private static Set<String> visibleOf(Set<String> claims,JsonNode cards) {
        return analogyIds(cards).stream().filter(claims::contains).collect(Collectors.toSet());
    }

    private static Set<String> analogyIds(JsonNode cards) {
        return cards.valueStream().filter(card->card.path("kind").asString().equals("analogy"))
                .map(card->card.path("id").asString()).collect(Collectors.toSet());
    }

    private static Set<String> otherPendingNotes(JsonNode graph,UUID target) {
        String note=target.toString();
        return graph.path("pendingNotes").valueStream()
                .flatMap(pair->java.util.stream.Stream.of(pair.path("a").path("noteId"),pair.path("b").path("noteId")))
                .map(JsonNode::asString).filter(id->!id.equals(note)).collect(Collectors.toSet());
    }

    private AnalogyCard scoredCard(N a,N b,String position,String idea,double similarity) {
        AnalogyCard card=card(a,b,position,idea,DIFFERENCE,item(a,"버스",E1,b,"CPU",S1),item(a,"프레임",E2,b,"time quantum",S2));
        return new AnalogyCard(card.a(),card.b(),card.idea(),card.difference(),similarity,card.items());
    }

    private UUID storedAnalogyClaim(String idea) {
        return jdbc.queryForObject("select claim_id from analysis_result where user_id=? and kind='analogy' and conclusion=?",
                UUID.class,userId,idea);
    }

    // ---- 답하기 · 챗봇 · 그래프 ----

    @Test void 답하기_세_가지와_충돌은_기존_추천과_같은_규칙이고_검토_이벤트는_후보_API에_보이지_않는다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY);
        analyze(e.id(),List.of(card(e,s,"u",IDEA+"이해",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,s,"k",IDEA+"앎",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,s,"c",IDEA+"모름",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),
                w->List.of(result(w,List.of(e.id(),s.id()),"새 결론")));
        UUID understood=storedAnalogyClaim(IDEA+"이해"),known=storedAnalogyClaim(IDEA+"앎"),confused=storedAnalogyClaim(IDEA+"모름");
        String conflict=feedbackStatus(understood,"understood")+"/"+feedbackStatus(understood,"understood")+"/"+feedbackStatus(understood,"known");
        assertEquals("204/204/409",conflict);
        // 비슷한 개념 카드의 답은 recommendation_feedback에만 남고 검토 이벤트·검토 상태는 바뀌지 않는다
        assertEquals("unreviewed",reviewStatus(understood));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_review_event e join analysis_result r on r.id=e.result_id where r.claim_id=?",Integer.class,understood));
        assertEquals(1,jdbc.queryForObject("select count(*) from recommendation_feedback f join analysis_result r on r.id=f.result_id where r.claim_id=? and f.action='understood'",Integer.class,understood));
        assertEquals(204,feedbackStatus(known,"known"));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_review_event e join analysis_result r on r.id=e.result_id where r.claim_id=?",Integer.class,known));assertEquals("unreviewed",reviewStatus(known));
        assertEquals(204,feedbackStatus(confused,"confused"));assertEquals(204,feedbackStatus(confused,"confused"));
        assertEquals("unreviewed",reviewStatus(confused));assertEquals(0,jdbc.queryForObject("select count(*) from analysis_review_event e join analysis_result r on r.id=e.result_id where r.claim_id=?",Integer.class,confused));
        // 이해가 안 됨 뒤에는 목록에 남고 최종 답을 받을 수 있다
        assertEquals(List.of("모름"),json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(c->c.path("kind").asString().equals("analogy"))
                .map(c->c.path("conclusion").asString().replace(IDEA,"")).toList());
        assertEquals("confused",json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(c->c.path("kind").asString().equals("analogy")).findFirst().orElseThrow().path("status").asString());
        assertEquals(204,feedbackStatus(confused,"known"));
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        JsonNode invalid=json(call("POST","/api/recommendations/"+known+"/feedback","{\"action\":\"maybe\"}").andExpect(status().isBadRequest()));
        assertEquals("action",invalid.path("error").path("details").path("fields").get(0).path("field").asString());
        // 다른 사용자의 카드 id는 기존과 같은 404, 없는 id도 404
        call("POST","/api/recommendations/"+understood+"/feedback","{\"action\":\"understood\"}",otherBearer).andExpect(status().isNotFound());
        call("POST","/api/recommendations/"+UUID.randomUUID()+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNotFound());
        call("POST","/api/recommendations/"+understood+"/chat","{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}",otherBearer).andExpect(status().isNotFound());
        // 새 결론 카드의 답은 지금처럼 검토 이벤트(accept)를 남기고 검토 상태가 accepted가 된다
        UUID conclusion=conclusionId("새 결론");feedback(conclusion,"understood");
        assertEquals("accepted",reviewStatus(conclusion));assertEquals(1,jdbc.queryForObject("select count(*) from analysis_review_event e join analysis_result r on r.id=e.result_id where r.claim_id=?",Integer.class,conclusion));
        assertEquals("new_understanding",jdbc.queryForObject("select e.learning from analysis_review_event e join analysis_result r on r.id=e.result_id where r.claim_id=?",String.class,conclusion));
        // 켜져 있어도 GET /reviews에는 새 결론 카드의 이벤트뿐이고 비슷한 개념 카드의 흔적이 없다. 결과 id는 후보 API에서 404다
        JsonNode reviewed=json(call("GET","/api/reviews",null)).path("reviews");assertEquals(1,reviewed.size());
        assertEquals(jdbc.queryForObject("select id from analysis_result where claim_id=?",UUID.class,conclusion).toString(),reviewed.get(0).path("candidateId").asString());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_review_event e join analysis_result r on r.id=e.result_id where r.kind='analogy'",Integer.class));
        UUID resultId=jdbc.queryForObject("select id from analysis_result where claim_id=? order by created_at desc limit 1",UUID.class,understood);
        call("GET","/api/candidates/"+resultId,null).andExpect(status().isNotFound());
        call("POST","/api/candidates/"+resultId+"/review",review("k1")).andExpect(status().isNotFound());
        assertTrue(json(call("GET","/api/candidates?view=history&limit=5",null)).path("results").valueStream().noneMatch(r->r.path("id").asString().equals(resultId.toString())));
        assertEquals(1,json(call("GET","/api/candidates?view=history&limit=5",null)).path("results").size());
    }

    @Test void 최종_답을_받은_카드도_지금_노트를_지우면_카드와_답이_함께_지워지고_다른_쪽_노트는_근거_소실이다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY),t=newNote("다른 노트",null,S_BODY);
        analyze(e.id(),List.of(card(e,s,"d1",IDEA+"이해",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,t,"d2",IDEA+"앎",DIFFERENCE,item(e,"버스",E1,t,"CPU",S1),item(e,"프레임 길이 상한",E2,t,"time quantum",S2))),null);
        UUID understood=cardById(e.id(),IDEA+"이해"),known=cardById(e.id(),IDEA+"앎");
        feedback(understood,"understood");feedback(known,"known");
        // 답한 뒤에도 후보·검토 API에 흔적이 없다
        assertTrue(json(call("GET","/api/reviews",null)).path("reviews").isEmpty());
        assertTrue(json(call("GET","/api/candidates?view=history&limit=5",null)).path("results").isEmpty());
        assertTrue(json(call("GET","/api/candidates",null)).path("results").isEmpty());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_review_event where user_id=?",Integer.class,userId));
        assertEquals(2,jdbc.queryForObject("select count(*) from recommendation_feedback where user_id=?",Integer.class,userId));
        assertEquals(409,feedbackStatus(understood,"known"));assertEquals(204,feedbackStatus(known,"known"));

        // 다른 쪽 노트(B)를 지우면 그 카드는 근거 소실이다
        call("DELETE","/api/notes/"+t.id(),null).andExpect(status().isNoContent());
        assertNull(jdbc.queryForObject("select g.b_note_id from analysis_analogy g join analysis_result r on r.id=g.result_id where r.claim_id=?",UUID.class,known));
        assertEquals(1,json(call("GET","/api/graph/bridges",null)).path("summary").path("evidenceLost").asInt());
        // 지금 노트(A)를 지우면 카드와 답이 함께 지워진다
        call("DELETE","/api/notes/"+e.id(),null).andExpect(status().isNoContent());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_analogy where user_id=?",Integer.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_analogy_item i join analysis_analogy g on g.result_id=i.result_id where g.user_id=?",Integer.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from recommendation_feedback where user_id=?",Integer.class,userId));
        assertTrue(json(call("GET","/api/graph/bridges",null)).path("bridges").isEmpty());
    }

    @Test void 챗봇은_같은_경로로_카드의_공통_발상과_다른_점_앞의_대응_항목_두_개를_배경_자료로_보낸다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY),plain=newNote("제목 없는 노트",null,E_BODY);
        var depth=new AnalogyCard.Side(e.id(),0,List.of("이더넷 🧵","프레임 길이 상한"),"이더넷|d|0",AiResponseValidator.hash("x1"));
        var rr=new AnalogyCard.Side(s.id(),0,List.of("CPU 스케줄링","Round Robin"),"CPU|d|0",AiResponseValidator.hash("x2"));
        analyze(e.id(),List.of(new AnalogyCard(depth,rr,IDEA,DIFFERENCE,0.7,List.of(item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),
                // 제목 경로가 없는 쪽은 노트 제목을 쓴다
                new AnalogyCard(new AnalogyCard.Side(e.id(),0,List.of(),"이더넷|n|0",AiResponseValidator.hash("x3")),new AnalogyCard.Side(plain.id(),0,List.of(),"제목없음|n|0",AiResponseValidator.hash("x4")),
                        IDEA+"2",DIFFERENCE,0.6,List.of(item(e,"버스",E1,plain,"버스2",E1),item(e,"프레임",E2,plain,"프레임2",E2)))),null);
        UUID card=cardById(e.id(),IDEA),second=cardById(e.id(),IDEA+"2");
        for(UUID id:List.of(card,second)) {
            server.enqueue(new ScriptedAiServer.Reply(200,"event: start\ndata: {}\n\nevent: delta\ndata: {\"text\":\"쉽게 말하면\"}\n\nevent: done\ndata: {\"stopReason\":\"end_turn\"}\n\n",Map.of("Content-Type","text/event-stream")));
            String conversation=UUID.randomUUID().toString();
            var started=call("POST","/api/recommendations/"+id+"/chat","{\"conversationId\":\""+conversation+"\",\"messages\":[{\"role\":\"user\",\"content\":\"무슨 뜻이야?\"}]}").andReturn();
            assertTrue(started.getRequest().isAsyncStarted(),started.getResponse().getStatus()+" "+started.getResponse().getContentAsString(StandardCharsets.UTF_8));
            started.getAsyncResult(10000);
            String stream=started.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(stream.contains("event:delta") && stream.contains("event:done"));
            JsonNode knowledge=mapper.readTree(chatRequest(conversation).body()).path("knowledge");
            assertEquals(List.of("newKeyword","conclusion","evidence","external"),fields(knowledge));
            boolean first=id.equals(card);
            assertEquals(first?"프레임 길이 상한 ↔ Round Robin":"이더넷 ↔ 제목 없는 노트",knowledge.path("newKeyword").asString());
            assertEquals((first?IDEA:IDEA+"2")+"\n다른 점: "+DIFFERENCE,knowledge.path("conclusion").asString());
            JsonNode evidence=knowledge.path("evidence");assertEquals(4,evidence.size());
            assertEquals(List.of("A","B","A","B"),evidence.valueStream().map(x->x.path("label").asString()).toList());
            assertEquals(first?List.of("버스","CPU","프레임 길이 상한","time quantum"):List.of("버스","버스2","프레임","프레임2"),evidence.valueStream().map(x->x.path("keyword").asString()).toList());
            assertEquals(List.of("이더넷",first?"CPU 스케줄링":"제목 없는 노트","이더넷",first?"CPU 스케줄링":"제목 없는 노트"),evidence.valueStream().map(x->x.path("note").asString()).toList());
            assertEquals(first?List.of(E1,S1,E2,S2):List.of(E1,E1,E2,E2),evidence.valueStream().map(x->x.path("text").asString()).toList());
            assertTrue(knowledge.path("external").isEmpty());
        }
    }

    @Test void 근거를_잃은_카드의_챗봇은_404이고_지운_노트의_문장을_AI에_보내지_않는다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY),t=newNote("다른 노트",null,S_BODY);
        analyze(e.id(),List.of(card(e,s,"l1",IDEA+"지움",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,t,"l2",IDEA+"고침",DIFFERENCE,item(e,"버스",E1,t,"CPU",S1),item(e,"프레임 길이 상한",E2,t,"time quantum",S2))),null);
        UUID deleted=cardById(e.id(),IDEA+"지움"),edited=cardById(e.id(),IDEA+"고침");
        // 이해가 안 됨으로 답해 두면 근거를 잃어도 카드는 남는다(그래프에서 근거 소실로 보인다)
        feedback(deleted,"confused");feedback(edited,"confused");
        call("DELETE","/api/notes/"+s.id(),null).andExpect(status().isNoContent());
        call("PUT","/api/notes/"+t.id(),mapper.writeValueAsString(Map.of("title",t.title(),"body","근거 문장이 모두 없는 본문이다.","version",0))).andExpect(status().isOk());
        server.clearRequests();
        for(UUID id:List.of(deleted,edited))
            call("POST","/api/recommendations/"+id+"/chat","{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}").andExpect(status().isNotFound());
        assertThrows(IllegalStateException.class,()->server.takeRequest(java.time.Duration.ofMillis(300)),"AI에 챗봇 요청을 보내지 않는다");
    }

    @Test void 그래프_v2는_켜진_계정에_연결의_kind와_analogy를_주고_답_대기는_함께_센다() throws Exception {
        UUID net=topic("네트워크"),os=topic("운영체제"),db=topic("데이터베이스");
        N e=newNote("이더넷",net,E_BODY),s=newNote("CPU 스케줄링",os,S_BODY),c=newNote("인덱스",db,"B+트리 인덱스는 범위 검색이 빠르다.");
        analyze(e.id(),List.of(card(e,s,"g1",IDEA+"이해",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,s,"g2",IDEA+"대기",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),
                w->List.of(result(w,List.of(e.id(),c.id()),"새 결론 이해"),result(w,List.of(e.id(),c.id()),"새 결론 대기")));
        UUID analogyAnswered=storedAnalogyClaim(IDEA+"이해");
        UUID conclusionAnswered=json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(x->x.path("conclusion").asString().equals("새 결론 이해")).map(x->UUID.fromString(x.path("id").asString())).findFirst().orElseThrow();
        feedback(analogyAnswered,"understood");feedback(conclusionAnswered,"understood");
        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()));
        JsonNode bridges=graph.path("bridges");assertEquals(2,bridges.size());
        JsonNode analogy=bridges.valueStream().filter(b->b.path("kind").asString().equals("analogy")).findFirst().orElseThrow();
        JsonNode conclusion=bridges.valueStream().filter(b->b.path("kind").asString().equals("conclusion")).findFirst().orElseThrow();
        assertEquals(List.of("id","revision","status","answeredAt","conclusion","relatedKeywords","a","b","externalKnowledge","crossTopic","evidenceLost","kind","analogy"),fields(analogy));
        assertEquals(List.of("id","revision","status","answeredAt","conclusion","relatedKeywords","a","b","externalKnowledge","crossTopic","evidenceLost","kind"),fields(conclusion));
        assertEquals(analogyAnswered.toString(),analogy.path("id").asString());assertEquals("understood",analogy.path("status").asString());assertEquals(IDEA+"이해",analogy.path("conclusion").asString());
        assertTrue(analogy.path("relatedKeywords").isEmpty());assertTrue(analogy.path("externalKnowledge").isNull());assertTrue(analogy.path("crossTopic").asBoolean());assertFalse(analogy.path("evidenceLost").asBoolean());
        assertEquals(net.toString(),analogy.path("a").path("topic").path("id").asString());assertEquals(E1,analogy.path("a").path("evidence").path("quote").asString());
        assertEquals(os.toString(),analogy.path("b").path("topic").path("id").asString());assertEquals(S1,analogy.path("b").path("evidence").path("quote").asString());
        assertEquals(2,analogy.path("analogy").path("mappings").size());assertEquals(analogy.path("a").path("evidence"),analogy.path("analogy").path("mappings").get(0).path("evidenceA"));
        assertEquals(2,graph.path("summary").path("understood").asInt());assertEquals(2,graph.path("summary").path("pending").asInt());
        // 답 대기: 새 결론 하나(이더넷-인덱스)와 비슷한 개념 하나(이더넷-CPU)가 각자 노트 쌍으로 센다
        assertEquals(2,graph.path("pendingNotes").size());
        // 이더넷(네트워크)은 두 연결(CPU 스케줄링·인덱스)의 한쪽이고, 운영체제·데이터베이스는 하나씩이다
        Map<String,Integer> cross=new LinkedHashMap<>();for(JsonNode topic:graph.path("topics")) cross.put(topic.path("name").asString(),topic.path("crossCount").asInt());
        assertEquals(Map.of("네트워크",2,"운영체제",1,"데이터베이스",1),cross);
    }

    @Test void answeredSameNotes는_같은_종류끼리만_센다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY);
        analyze(e.id(),List.of(card(e,s,"a1",IDEA+"1",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,s,"a2",IDEA+"2",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2)),
                card(e,s,"a3",IDEA+"3",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),
                w->List.of(result(w,List.of(e.id(),s.id()),"새 결론1"),result(w,List.of(e.id(),s.id()),"새 결론2"),result(w,List.of(e.id(),s.id()),"새 결론3")));
        feedback(storedAnalogyClaim(IDEA+"1"),"understood");feedback(storedAnalogyClaim(IDEA+"2"),"known");
        UUID conclusion=conclusionId("새 결론1");feedback(conclusion,"understood");
        Map<String,Integer> counts=new LinkedHashMap<>();
        for(JsonNode item:json(call("GET","/api/recommendations",null)).path("recommendations")) counts.put(item.path("kind").asString()+":"+item.path("conclusion").asString(),item.path("answeredSameNotes").asInt());
        assertEquals(Map.of("analogy:"+IDEA+"3",2,"conclusion:새 결론2",1,"conclusion:새 결론3",1),counts);
    }

    // ---- 꺼진 계정 = 지금과 같음 ----

    @Test void 꺼진_계정의_응답은_비슷한_개념_행이_없을_때와_글자_그대로_같다() throws Exception {
        UUID net=topic("네트워크"),os=topic("운영체제"),db=topic("데이터베이스");
        N e=newNote("이더넷",net,E_BODY),s=newNote("CPU 스케줄링",os,S_BODY),c=newNote("인덱스",db,"B+트리 인덱스는 범위 검색이 빠르다."),d=newNote("메모",null,S_BODY);
        flag(false,"developers");
        String eJob=analyze(e.id(),List.of(),w->List.of(result(w,List.of(e.id(),c.id()),"결론 이해"),result(w,List.of(e.id(),c.id()),"결론 대기"),result(w,List.of(e.id(),s.id()),"결론 앎")));
        String sJob=analyze(s.id(),List.of(),null);
        flag(true,"all");
        UUID understood=conclusionId("결론 이해"),known=conclusionId("결론 앎");
        feedback(understood,"understood");feedback(known,"known");
        UUID conclusionResult=jdbc.queryForObject("select id from analysis_result where claim_id=? and kind<>'analogy'",UUID.class,understood);
        List<UUID> allNotes=List.of(e.id(),s.id(),c.id(),d.id());
        flag(false,"developers");

        Map<String,String> baseline=snapshot(eJob,sJob,e.id(),s.id(),conclusionResult,allNotes);
        assertTrue(baseline.get("job").contains("결론 대기"));
        // 기준도 새 코드가 만든다. 꺼진 계정의 응답에는 이 기능의 필드가 값이 null로라도 들어 있으면 안 된다.
        assertNoAnalogyFields(baseline);

        // 비슷한 개념 카드와 그에 대한 답을 만든다(켠 상태에서). 카드는 d의 작업에서 만든다: e·s의 작업을 다시 돌리면
        // 이전 결과의 freshness가 stale로 바뀌어 비슷한 개념 행과 상관없이 응답이 달라진다.
        flag(true,"all");
        var same=new AnalogyCard.Item[] {item(d,"CPU",S1,e,"버스",E1),item(d,"time quantum",S2,e,"프레임 길이 상한",E2)};
        String dJob=analyze(d.id(),List.of(card(d,e,"z1",IDEA+"이해",DIFFERENCE,same),card(d,e,"z2",IDEA+"앎",DIFFERENCE,same),card(d,s,"z3",IDEA+"모름",DIFFERENCE,item(d,"가",S1,s,"나",S1),item(d,"다",S2,s,"라",S2)),
                card(d,e,"z4",IDEA+"대기",DIFFERENCE,same)),null);
        UUID analogyUnderstood=storedAnalogyClaim(IDEA+"이해"),analogyKnown=storedAnalogyClaim(IDEA+"앎"),analogyConfused=storedAnalogyClaim(IDEA+"모름");
        feedback(analogyUnderstood,"understood");feedback(analogyKnown,"known");feedback(analogyConfused,"confused");
        // 비슷한 개념 답이 새 결론의 답보다 오래됐다: 받아들인 지식을 상한 뒤에 거르면 limit 1 자리를 차지한다
        jdbc.update("update recommendation_feedback f set created_at=now()-interval '2 days' from analysis_result r where r.id=f.result_id and r.kind='analogy' and f.action='understood'");
        assertEquals(4,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
        JsonNode on=json(call("GET","/api/recommendation-jobs/"+eJob,null));
        assertEquals("analogy",on.path("recommendations").valueStream().map(x->x.path("kind").asString()).reduce((x,y)->y).orElseThrow());

        // 꺼짐(enabled=false)과 개발자 계정만 단계의 일반 계정은 모두 baseline과 같다
        for(boolean enabled:new boolean[] {false,true}) {
            flag(enabled,"developers");
            assertSameBodies(baseline,snapshot(eJob,sJob,e.id(),s.id(),conclusionResult,allNotes),"enabled="+enabled);
            assertEquals(4,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
            // 비슷한 개념 카드 id로 답하기·챗봇을 부르면 없는 추천과 같은 404, 후보·검토 API도 404다
            // 카드 id(주장 id)와 결과의 지문 id(recommendation_id) 어느 쪽으로 불러도 같다
            var analogyIds=new ArrayList<UUID>(List.of(analogyUnderstood,analogyKnown,analogyConfused));
            analogyIds.addAll(jdbc.queryForList("select distinct recommendation_id from analysis_result where kind='analogy' and user_id=?",UUID.class,userId));
            for(UUID id:analogyIds) {
                call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNotFound());
                call("POST","/api/recommendations/"+id+"/chat","{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}").andExpect(status().isNotFound());
            }
            for(UUID resultId:jdbc.queryForList("select id from analysis_result where kind='analogy' and user_id=?",UUID.class,userId)) {
                call("GET","/api/candidates/"+resultId,null).andExpect(status().isNotFound());
                call("POST","/api/candidates/"+resultId+"/review",review("k-"+resultId)).andExpect(status().isNotFound());
            }
            // 개발자 작업에서만 있던 노트도 이 계정에는 결과가 없는 작업이다
            JsonNode dOff=job(dJob);assertEquals("NO_RECOMMENDATIONS",dOff.path("outcome").asString());assertTrue(dOff.path("recommendations").isEmpty());
        }
        // 켜진 계정은 같은 DB에서 비슷한 개념 카드를 본다(위 비교가 헛돌지 않는다는 확인)
        flag(true,"all");
        assertNotEquals(baseline.get("list"),text(call("GET","/api/recommendations",null)));
        assertNotEquals(baseline.get("graph"),text(call("GET","/api/graph/bridges",null)));
        // 개발자 단계에서는 개발자 계정에만 보인다
        flag(true,"developers");
        jdbc.update("update app_user set email='dev@example.com' where id=?",userId);
        try {
            assertNotEquals(baseline.get("list"),text(call("GET","/api/recommendations",null)));
            assertNotEquals(baseline.get("job"),text(call("GET","/api/recommendation-jobs/"+eJob,null)));
        } finally { jdbc.update("update app_user set email='fixture@example.com' where id=?",userId); }
        assertSameBodies(baseline,snapshot(eJob,sJob,e.id(),s.id(),conclusionResult,allNotes),"restored");
        // 저장된 행은 지우지 않았고, 외부 지식 대기열에도 비슷한 개념 결과가 없다
        assertEquals(4,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
        assertEquals(0,jdbc.queryForObject("select count(*) from recommendation_external_knowledge k join analysis_result r on r.id=k.result_id where r.kind='analogy'",Integer.class));
        assertTrue(jdbc.queryForObject("select count(*) from recommendation_external_knowledge k join analysis_result r on r.id=k.result_id where r.kind<>'analogy' and r.user_id=?",Integer.class,userId)>0);
    }

    @Test void 받아들인_지식은_개수_상한을_세기_전에_비슷한_개념_답을_뺀다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY),c=newNote("인덱스",null,"B+트리 인덱스는 범위 검색이 빠르다.");
        analyze(e.id(),List.of(card(e,s,"k1",IDEA,DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),
                w->List.of(result(w,List.of(e.id(),c.id()),"새 결론")));
        feedback(cardById(e.id(),IDEA),"understood");
        // 비슷한 개념 답이 더 오래됐다: 밖에서 거르면 limit 1 자리를 차지해 받아들인 새 결론이 밀려난다
        jdbc.update("update recommendation_feedback f set created_at=now()-interval '3 days' from analysis_result r where r.id=f.result_id and r.kind='analogy'");
        feedback(conclusionId("새 결론"),"understood");
        List<UUID> all=List.of(e.id(),s.id(),c.id());
        assertEquals(1,tx.execute(x->acceptedKnowledge.forNotes(userId,all,1)).size());
        JsonNode first=tx.execute(x->acceptedKnowledge.forNotes(userId,all,1)).getFirst();
        assertEquals("새 결론",first.path("conclusion").asString());
        assertEquals(1,tx.execute(x->acceptedKnowledge.forNotes(userId,all,200)).size());
    }

    @Test void 외부_지식_대기열과_MCP_도구는_새_결론_카드만_본다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY),d=newNote("메모",null,E_BODY);
        // 근거로 쓰인 노트의 삭제 보호는 없어졌다(#217). 비슷한 개념 결과만 있는 작업과 새 결론 결과가 있는 작업을 함께 둔다.
        analyze(d.id(),List.of(card(d,s,"m1",IDEA,DIFFERENCE,item(d,"버스",E1,s,"CPU",S1),item(d,"프레임 길이 상한",E2,s,"time quantum",S2))),null);
        String jobId=analyze(e.id(),List.of(card(e,s,"m2",IDEA+"2",DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),
                w->List.of(result(w,List.of(e.id(),s.id()),"결론")));
        // 외부 지식은 새 결론 카드에만 대기열을 만든다
        assertEquals(1,jdbc.queryForObject("select count(*) from recommendation_external_knowledge k join analysis_result r on r.id=k.result_id where r.user_id=?",Integer.class,userId));
        // MCP: 켜진 계정에도 새 결론 카드만, outcome도 새 결론 카드만으로 정한다
        JsonNode tool=callTool("get_recommendations",Map.of("jobId",jobId)).path("structuredContent").path("job");
        assertEquals(1,tool.path("recommendations").size());assertEquals("결론",tool.path("recommendations").get(0).path("conclusion").asString());
        assertFalse(tool.path("recommendations").get(0).has("kind"));assertEquals("RECOMMENDED",tool.path("outcome").asString());
        assertEquals(2,job(jobId).path("recommendations").size());
        String analogyOnly=analyze(d.id(),List.of(),null);
        JsonNode byNote=callTool("get_recommendations",Map.of("noteId",d.id().toString())).path("structuredContent").path("job");
        assertEquals(analogyOnly,byNote.path("id").asString());assertEquals("NO_RECOMMENDATIONS",byNote.path("outcome").asString());assertTrue(byNote.path("recommendations").isEmpty());
        assertEquals("RECOMMENDED",job(analogyOnly).path("outcome").asString());
        assertEquals(1,job(analogyOnly).path("recommendations").size());
        // 요청 도구도 같다. 남은 작업은 끝내 둔다(다음 시험이 다른 작업을 가져가지 않게).
        ready();
        JsonNode request=callTool("request_recommendations",Map.of("noteId",d.id().toString()));
        JsonNode requested=request.path("structuredContent").path("job");
        assertEquals("pending",requested.path("status").asString(),request.toString());assertFalse(requested.has("kind"));
        work.complete(work.claim(),EMPTY);
    }

    @Test void 저장할_수_없는_카드는_건너뛰고_같은_지문의_중복_카드는_하나만_쓴다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY);
        UUID gone=UUID.randomUUID();
        var badName=card(e,s,"b1",IDEA,DIFFERENCE,new AnalogyCard.Item("",".",0,3,"가나다",0,3,"라마바"),item(e,"버스",E1,s,"CPU",S1));
        var missingNote=new AnalogyCard(new AnalogyCard.Side(e.id(),0,List.of("이더넷"),"이더넷|g|0",AiResponseValidator.hash("g1")),new AnalogyCard.Side(gone,0,List.of("없음"),"없음|g|0",AiResponseValidator.hash("g2")),
                IDEA,DIFFERENCE,0.5,List.of(item(e,"버스",E1,s,"CPU",S1),item(e,"프레임",E2,s,"선점",S2)));
        var good=card(e,s,"ok",IDEA,DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2));
        String jobId=analyze(e.id(),List.of(badName,missingNote,good,good),null);
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,UUID.fromString(jobId)));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
    }

    @Test void 다른_사용자의_카드는_보이지_않는다() throws Exception {
        N e=newNote("이더넷",null,E_BODY),s=newNote("CPU 스케줄링",null,S_BODY);
        String jobId=analyze(e.id(),List.of(card(e,s,"o1",IDEA,DIFFERENCE,item(e,"버스",E1,s,"CPU",S1),item(e,"프레임 길이 상한",E2,s,"time quantum",S2))),null);
        UUID id=cardById(e.id(),IDEA);
        call("GET","/api/recommendation-jobs/"+jobId,null,otherBearer).andExpect(status().isNotFound());
        assertTrue(json(call("GET","/api/recommendations",null,otherBearer)).path("recommendations").isEmpty());
        call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\"known\"}",otherBearer).andExpect(status().isNotFound());
        // 다른 사용자의 카드 id(주장 id·지문 id)로 챗봇을 불러도 없는 추천과 같은 404다
        UUID fingerprint=jdbc.queryForObject("select recommendation_id from analysis_result where claim_id=? limit 1",UUID.class,id);
        for(UUID other:List.of(id,fingerprint))
            call("POST","/api/recommendations/"+other+"/chat","{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}",otherBearer).andExpect(status().isNotFound());
        assertTrue(json(call("GET","/api/graph/bridges",null,otherBearer)).path("bridges").isEmpty());
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());
    }

    // ---- 보조 ----

    private Map<String,String> snapshot(String eJob,String sJob,UUID e,UUID s,UUID conclusionResult,List<UUID> allNotes) throws Exception {
        var out=new LinkedHashMap<String,String>();
        out.put("job",text(call("GET","/api/recommendation-jobs/"+eJob,null)));
        out.put("otherJob",text(call("GET","/api/recommendation-jobs/"+sJob,null)));
        out.put("list",text(call("GET","/api/recommendations",null)));
        out.put("graph",text(call("GET","/api/graph/bridges",null)));
        out.put("history",text(call("GET","/api/candidates?view=history&limit=5",null)));
        out.put("candidates",text(call("GET","/api/candidates",null)));
        out.put("candidate",text(call("GET","/api/candidates/"+conclusionResult,null)));
        out.put("reviews",text(call("GET","/api/reviews",null)));
        out.put("features",text(call("GET","/api/features",null)));
        out.put("mcpJob",callTool("get_recommendations",Map.of("jobId",eJob)).toString());
        out.put("mcpNote",callTool("get_recommendations",Map.of("noteId",s.toString())).toString());
        out.put("accepted",mapper.writeValueAsString(tx.execute(x->acceptedKnowledge.forNotes(userId,allNotes,200))));
        out.put("acceptedOne",mapper.writeValueAsString(tx.execute(x->acceptedKnowledge.forNotes(userId,allNotes,1))));
        return out;
    }
    /** 앞 시험이 쓰지 않고 남긴 대본 응답이 다음 시험의 요청에 쓰이지 않게 비운다. */
    private static void drainReplies() throws Exception {
        var field=ScriptedAiServer.class.getDeclaredField("replies");field.setAccessible(true);
        ((java.util.Collection<?>)field.get(server)).clear();
    }
    private static void assertNoAnalogyFields(Map<String,String> bodies) {
        for(var entry:bodies.entrySet()) for(String field:List.of("\"kind\"","\"analogy\"","\"analogyEnabled\""))
            assertFalse(entry.getValue().contains(field),entry.getKey()+"에 "+field+"가 있다: "+entry.getValue());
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
    private static String review(String key) {
        return "{\"expectedRevision\":1,\"action\":\"accept\",\"reason\":null,\"learning\":\"new_understanding\",\"editedConclusion\":null,\"idempotencyKey\":\""+key+"\"}";
    }
    private int count(UUID note) { return count(userId,note); }
    private int count(UUID user,UUID note) { return tx.execute(x->analogyResults.openCardCount(user,note)); }
    private void flag(boolean enabled,String audience) { jdbc.update("update feature_flag set enabled=?,audience=? where key='analogy'",enabled,audience); }
    private N newNote(String title,UUID topic,String body) throws Exception {
        UUID id=note(title,topic,body);
        return new N(id,title,jdbc.queryForObject("select body from note where id=?",String.class,id));
    }
    private AnalogyCard.Item item(N a,String aItem,String aQuote,N b,String bItem,String bQuote) {
        int as=a.body().indexOf(aQuote),bs=b.body().indexOf(bQuote);
        return new AnalogyCard.Item(aItem,bItem,Math.max(as,0),Math.max(as,0)+aQuote.length(),aQuote,Math.max(bs,0),Math.max(bs,0)+bQuote.length(),bQuote);
    }
    private AnalogyCard card(N a,N b,String key,String idea,String difference,AnalogyCard.Item... items) {
        return new AnalogyCard(side(a,key),side(b,key),idea,difference,0.8,List.of(items));
    }
    private AnalogyCard.Side side(N n,String key) {
        return new AnalogyCard.Side(n.id(),0,List.of(n.title()),n.title()+"|"+key+"|0",AiResponseValidator.hash(n.body()+key));
    }
    /** 추천 작업을 접수하고 claim해서 비슷한 개념 카드를 게시한 뒤 새 결론 결과와 함께 작업을 끝낸다. */
    private String analyze(UUID note,List<AnalogyCard> cards,Function<Work,List<JsonNode>> conclusions) throws Exception {
        ready();
        String job=json(call("POST","/api/notes/"+note+"/recommendation-jobs",null).andExpect(status().isAccepted())).path("id").asString();
        Work claimed=work.claim();assertEquals(UUID.fromString(job),claimed.id());
        List<JsonNode> results=conclusions==null?List.of():conclusions.apply(claimed);
        tx.executeWithoutResult(status->analogyResults.publish(claimed,cards));
        work.complete(claimed,new PipelineOutput(List.of(),List.of(),results));
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,UUID.fromString(job)));
        return job;
    }
    private JsonNode job(String id) throws Exception { return json(call("GET","/api/recommendation-jobs/"+id,null).andExpect(status().isOk())); }
    /** 이 노트의 가장 최근 작업이 보여 주는 비슷한 개념 카드. */
    private List<JsonNode> cardsOf(UUID note) throws Exception {
        String jobId=jdbc.queryForObject("select id from analysis_job where note_id=? order by created_at desc,id desc limit 1",String.class,note);
        return job(jobId).path("recommendations").valueStream().filter(c->"analogy".equals(c.path("kind").asString())).toList();
    }
    private List<JsonNode> cards(UUID note) throws Exception { return cardsOf(note); }
    private UUID cardWith(UUID a,UUID b) throws Exception {
        return json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(c->"analogy".equals(c.path("kind").asString()))
                .filter(c->java.util.Set.of(c.path("evidenceA").path("noteId").asString(),c.path("evidenceB").path("noteId").asString()).equals(java.util.Set.of(a.toString(),b.toString())))
                .map(c->UUID.fromString(c.path("id").asString())).findFirst().orElseGet(()->{
                    // 답한 카드는 목록에 없으므로 저장소에서 찾는다
                    return jdbc.queryForObject("select r.claim_id from analysis_result r join analysis_analogy g on g.result_id=r.id where r.user_id=? and ((g.a_note_id=? and g.b_note_id=?) or (g.a_note_id=? and g.b_note_id=?)) order by r.created_at desc limit 1",
                            UUID.class,userId,a,b,b,a);
                });
    }
    private UUID cardById(UUID note,String idea) throws Exception {
        return UUID.fromString(json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(c->idea.equals(c.path("conclusion").asString())).findFirst().orElseThrow().path("id").asString());
    }
    private UUID conclusionId(String conclusion) throws Exception {
        return UUID.fromString(json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(c->conclusion.equals(c.path("conclusion").asString())).findFirst().orElseThrow().path("id").asString());
    }
    private void feedback(UUID id,String action) throws Exception { assertEquals(204,feedbackStatus(id,action)); }
    private int feedbackStatus(UUID id,String action) throws Exception { return call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\""+action+"\"}").andReturn().getResponse().getStatus(); }
    private String reviewStatus(UUID claim) { return jdbc.queryForObject("select review_status from analysis_result where claim_id=? order by created_at desc,id desc limit 1",String.class,claim); }
    private static List<String> fields(JsonNode node) { var out=new ArrayList<String>();node.propertyNames().forEach(out::add);return out; }
    private static List<String> strings(JsonNode array) { return array.valueStream().map(JsonNode::asString).toList(); }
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
