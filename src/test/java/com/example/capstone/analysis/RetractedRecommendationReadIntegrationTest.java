package com.example.capstone.analysis;

import java.util.HashSet;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.domain.LinkCard;
import com.example.capstone.analysis.repository.AnalogyRecommendationRepository;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.repository.ExternalKnowledgeRepository;
import com.example.capstone.analysis.repository.LinkRecommendationRepository;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.service.LinkCardPublisher;
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 물린 작업과 물린 추천·카드 실행의 결과를 읽는 조회(#269). 노트 N을 더해 분석한 작업이 다른 두 노트 A·B 사이에 낸 결과는
 * N을 지우면 답하지 않은 것만 목록·그래프 v2·답하기·외부 지식에서 빠지고, 같은 주장을 예전 살아 있는 작업이 찾았으면 그 결과가 대표로 돌아온다.
 */
@SpringBootTest(properties={"capstone.ai.execution.readiness-cache=0s","capstone.ai.enabled=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.required-profiles=fixture","capstone.ai.execution.worker-enabled=false","capstone.ai.external-knowledge.enabled=true"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(RetractedRecommendationReadIntegrationTest.PipelineConfig.class)
class RetractedRecommendationReadIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server=server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only",2097152); } catch(Exception e) { throw new IllegalStateException(); } }
    static final AtomicReference<Function<Work,PipelineOutput>> action=new AtomicReference<>(work->new PipelineOutput(List.of(),List.of(),List.of()));
    @TestConfiguration static class PipelineConfig { @Bean @Primary AnalysisPipeline pipeline() { return work->action.get().apply(work); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url",()->server.baseUri().toString());p.add("capstone.ai.client.service-token",()->"synthetic-token-only");
    }
    static final String A_QUOTE="클라이언트는 응답 시간이 초과되면 같은 요청을 재전송한다.",B_QUOTE="멱등한 연산은 여러 번 실행해도 한 번 실행한 것과 결과가 같다.";

    @Autowired AnalysisWorkService work;
    @Autowired AnalogyResultRepository analogyResults;
    @Autowired LinkCardPublisher links;
    @Autowired RecommendationRepository recommendations;
    @Autowired AnalogyRecommendationRepository analogies;
    @Autowired LinkRecommendationRepository linkCards;
    @Autowired ExternalKnowledgeRepository externalKnowledge;
    @Autowired TransactionTemplate tx;

    record N(UUID id,String title,String body) { }

    @BeforeEach void reset() throws Exception {
        server.clearRequests();
        var field=ScriptedAiServer.class.getDeclaredField("replies");field.setAccessible(true);((java.util.Collection<?>)field.get(server)).clear();
        jdbc.update("update feature_flag set enabled=true,audience='all' where key in ('analogy','link_cards')");
        jdbc.update("update feature_flag set enabled=true where key='graph_v2'");
    }

    @Test void 답하지_않은_물린_결과는_목록과_그래프에서_빠지고_답한_결과는_남는다() throws Exception {
        N a=newNote("재시도","# 재시도\n\n"+A_QUOTE+"\n"),b=newNote("멱등성","# 멱등성\n\n"+B_QUOTE+"\n"),n=newNote("새 노트","# 새 노트\n\n잠깐 더한 노트다.\n");
        analyze(n.id(),w->List.of(result(w,List.of(a.id(),b.id()),"숨김"),result(w,List.of(a.id(),b.id()),"이해함"),result(w,List.of(a.id(),b.id()),"혼란")),List.of(),List.of());
        UUID hidden=claim("숨김"),understood=claim("이해함"),confused=claim("혼란");
        feedback(understood,"understood");feedback(confused,"confused");
        assertEquals(Set.of(hidden,confused),ids(recommendations.open(userId)));

        call("DELETE","/api/notes/"+n.id(),null).andExpect(status().isNoContent());
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_job where user_id=? and retracted_at is not null",Integer.class,userId));

        // 답하지 않은 주장만 빠진다. 이해가 안 됨만 남긴 주장도 답한 주장이라 남는다.
        assertEquals(Set.of(confused),ids(recommendations.open(userId)));
        assertEquals(Set.of(understood,confused),ids(recommendations.bridges(userId)));
        assertEquals(Set.of(confused),listIds());
        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()));
        assertEquals(Set.of(understood.toString(),confused.toString()),new HashSet<>(graph.path("bridges").valueStream().map(x->x.path("id").asString()).toList()));
        // 빠진 주장은 없는 추천과 같다
        assertEquals(404,feedbackStatus(hidden,"understood"));
    }

    @Test void 같은_주장을_찾은_예전_살아_있는_작업의_결과가_대표로_돌아온다() throws Exception {
        N a=newNote("재시도","# 재시도\n\n"+A_QUOTE+"\n"),b=newNote("멱등성","# 멱등성\n\n"+B_QUOTE+"\n");
        String old=analyze(a.id(),w->List.of(result(w,List.of(a.id(),b.id()),"공통")),List.of(),List.of());
        UUID oldResult=resultOf(old,"공통");
        N n=newNote("새 노트","# 새 노트\n\n잠깐 더한 노트다.\n");
        String added=analyze(n.id(),w->List.of(result(w,List.of(a.id(),b.id()),"공통")),List.of(),List.of());
        UUID newResult=resultOf(added,"공통"),claim=claim("공통");
        assertEquals(newResult.toString(),row(recommendations.open(userId),claim).path("resultId").asString());

        call("DELETE","/api/notes/"+n.id(),null).andExpect(status().isNoContent());
        assertEquals(oldResult.toString(),row(recommendations.open(userId),claim).path("resultId").asString());
        assertEquals(List.of(claim.toString()),job(old).path("recommendations").valueStream().map(x->x.path("id").asString()).toList());
        // 피드백은 돌아온 대표 결과에 기록한다
        feedback(claim,"understood");
        assertEquals(oldResult,jdbc.queryForObject("select result_id from recommendation_feedback where user_id=?",UUID.class,userId));
    }

    @Test void 노트의_물린_작업은_이전_작업의_카드로_돌아가고_외부_지식도_가져가지_않는다() throws Exception {
        N a=newNote("재시도","# 재시도\n\n"+A_QUOTE+"\n"),b=newNote("멱등성","# 멱등성\n\n"+B_QUOTE+"\n");
        String before=analyze(a.id(),w->List.of(result(w,List.of(a.id(),b.id()),"이전")),List.of(),List.of());
        N n=newNote("새 노트","# 새 노트\n\n잠깐 더한 노트다.\n");
        String after=analyze(a.id(),w->List.of(result(w,List.of(a.id(),b.id()),"새로")),List.of(),List.of());
        assertEquals(Set.of("이전","새로"),conclusions(job(after)));

        call("DELETE","/api/notes/"+n.id(),null).andExpect(status().isNoContent());
        assertNotNull(jdbc.queryForObject("select retracted_at from analysis_job where id=?",java.sql.Timestamp.class,UUID.fromString(after)));
        assertEquals(Set.of("이전"),conclusions(job(after)));
        assertEquals(Set.of("이전"),conclusions(job(before)));
        // 대기 중인 외부 지식 가운데 물린 작업의 결과는 가져가지 않는다
        var claimed=new HashSet<UUID>();
        for(JsonNode row;(row=tx.execute(s->externalKnowledge.claim(UUID.randomUUID())))!=null;) claimed.add(UUID.fromString(row.path("resultId").asString()));
        assertTrue(claimed.contains(resultOf(before,"이전")));assertFalse(claimed.contains(resultOf(after,"새로")));
    }

    @Test void 물린_추천_실행의_비슷한_개념_카드는_빠지고_답한_카드는_남는다() throws Exception {
        N e=newNote("이더넷","# 이더넷\n\n여러 노드가 버스 하나를 함께 쓴다.\n"),s=newNote("스케줄링","# 스케줄링\n\nFCFS에서는 먼저 온 프로세스가 CPU를 쓴다.\n"),
          t=newNote("캐시","# 캐시\n\n자주 쓰는 값을 가까운 곳에 둔다.\n");
        String job=analyze(e.id(),null,List.of(analogy(e,s,"p1","숨길 발상"),analogy(e,t,"p2","답한 발상")),List.of());
        UUID hidden=analogyClaim("숨길 발상"),answered=analogyClaim("답한 발상");
        feedback(answered,"understood");
        assertEquals(1,jdbc.update("update analysis_analogy_run set retracted_at=statement_timestamp() where job_id=?",UUID.fromString(job)));

        assertTrue(analogies.open(userId).isEmpty());assertTrue(analogies.openFor(userId,e.id(),3).isEmpty());assertEquals(0,analogies.openCount(userId,e.id()));
        assertEquals(Set.of(answered),ids(analogies.bridges(userId)));
        assertFalse(listIds().contains(hidden));
        assertEquals(404,feedbackStatus(hidden,"understood"));
        assertEquals(204,feedbackStatus(answered,"understood"));
    }

    @Test void 물린_카드_실행의_연결형_카드는_같은_주장의_예전_카드로_돌아간다() throws Exception {
        N a=newNote("재시도","# 재시도\n\n"+A_QUOTE+"\n"),b=newNote("멱등성","# 멱등성\n\n"+B_QUOTE+"\n");
        String old=analyze(a.id(),null,List.of(),List.of(link(a,b,"r1","derived")));
        String latest=analyze(a.id(),null,List.of(),List.of(link(a,b,"r1","hop")));
        JsonNode card=linkCards.open(userId).getFirst();
        assertEquals(linkResult(latest).toString(),card.path("resultId").asString());assertEquals("hop",card.path("link").path("reach").asString());

        assertEquals(1,jdbc.update("update analysis_link_run set retracted_at=statement_timestamp() where job_id=?",UUID.fromString(latest)));
        card=linkCards.open(userId).getFirst();
        assertEquals(linkResult(old).toString(),card.path("resultId").asString());assertEquals("derived",card.path("link").path("reach").asString());
        // 예전 카드 실행도 물리면 답하지 않은 카드는 없다
        jdbc.update("update analysis_link_run set retracted_at=statement_timestamp() where job_id=?",UUID.fromString(old));
        assertTrue(linkCards.open(userId).isEmpty());assertEquals(0,linkCards.openCount(userId,a.id()));
    }

    // ---- 보조 ----

    private N newNote(String title,String body) throws Exception {
        UUID id=note(title,null,body);
        return new N(id,title,jdbc.queryForObject("select body from note where id=?",String.class,id));
    }
    /** 추천 작업을 접수하고 claim해서 비슷한 개념 카드를 게시한 뒤 새 결론 결과와 함께 끝내고, 실행 흐름처럼 연결형 카드를 게시한다. */
    private String analyze(UUID note,Function<Work,List<JsonNode>> conclusions,List<AnalogyCard> analogyCards,List<LinkCard> linkCardsToPublish) throws Exception {
        server.enqueue(new ScriptedAiServer.Reply(200,"{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"fixture\"]}",Map.of()));
        String job=json(call("POST","/api/notes/"+note+"/recommendation-jobs",null).andExpect(status().isAccepted())).path("id").asString();
        Work claimed=work.claim();assertEquals(UUID.fromString(job),claimed.id());
        List<JsonNode> results=conclusions==null?List.of():conclusions.apply(claimed);
        tx.executeWithoutResult(s->analogyResults.publish(claimed,analogyCards));
        work.complete(claimed,new PipelineOutput(List.of(),List.of(),results));
        links.publish(userId,UUID.fromString(job),linkCardsToPublish);
        return job;
    }
    private ObjectNode result(Work job,List<UUID> noteIds,String conclusion) {
        ObjectNode r=mapper.createObjectNode();UUID id=UUID.randomUUID();r.put("id",id.toString());r.put("ref",id.toString());r.put("identitySha256",AiResponseValidator.hash(id.toString()));r.put("kind","graph");r.put("conclusion",conclusion);r.putArray("conditions");r.putArray("trace");
        ObjectNode detail=r.putObject("detail");detail.put("hypothesis",false);
        detail.putObject("path").putArray("concepts").addObject().put("conceptId",UUID.randomUUID().toString()).put("label",conclusion);
        r.put("derivationStatus","conclusion");r.put("soundness","sound");r.putArray("dependsOn");
        var novelty=r.putArray("noveltyNoteIds");var evidence=r.putArray("evidence");
        for(UUID note:noteIds) {
            JsonNode doc=job.documents().stream().filter(d->d.path("noteId").asString().equals(note.toString())).findFirst().orElseThrow();
            novelty.add(note.toString());var e=evidence.addObject();e.set("snapshotId",doc.path("snapshotId"));e.put("claimRef","c"+noteIds.indexOf(note));e.put("startOffset",0);e.put("endOffset",doc.path("body").asString().length());e.put("quote",doc.path("body").asString());
        }
        return r;
    }
    private AnalogyCard analogy(N a,N b,String key,String idea) {
        String aQuote=a.body().lines().filter(l->!l.isBlank() && !l.startsWith("#")).findFirst().orElseThrow(),bQuote=b.body().lines().filter(l->!l.isBlank() && !l.startsWith("#")).findFirst().orElseThrow();
        int as=a.body().indexOf(aQuote),bs=b.body().indexOf(bQuote);
        var item=new AnalogyCard.Item(a.title(),b.title(),as,as+aQuote.length(),aQuote,bs,bs+bQuote.length(),bQuote);
        return new AnalogyCard(side(a,key),side(b,key),idea,"다른 점",0.8,List.of(item));
    }
    private static AnalogyCard.Side side(N n,String key) { return new AnalogyCard.Side(n.id(),0,List.of(n.title()),n.title()+"|"+key+"|0",AiResponseValidator.hash(n.body()+key)); }
    private static LinkCard link(N a,N b,String pair,String reach) {
        int as=a.body().indexOf(A_QUOTE),bs=b.body().indexOf(B_QUOTE);
        return new LinkCard(new LinkCard.Side(a.id(),0,as,as+A_QUOTE.length(),A_QUOTE),new LinkCard.Side(b.id(),0,bs,bs+B_QUOTE.length(),B_QUOTE),"다시 보낸 요청도 멱등하면 안전하다.",
                new LinkCard.Source("멱등한 요청은 다시 보내도 된다.","https://www.rfc-editor.org/rfc/rfc9110"),reach,List.of(),AiResponseValidator.hash("link-pair-fixture:"+pair));
    }
    private UUID claim(String conclusion) { return jdbc.queryForObject("select claim_id from analysis_result where user_id=? and conclusion=? limit 1",UUID.class,userId,conclusion); }
    private UUID analogyClaim(String idea) { return jdbc.queryForObject("select claim_id from analysis_result where user_id=? and kind='analogy' and conclusion=?",UUID.class,userId,idea); }
    private UUID resultOf(String job,String conclusion) { return jdbc.queryForObject("select id from analysis_result where job_id=? and conclusion=?",UUID.class,UUID.fromString(job),conclusion); }
    private UUID linkResult(String job) { return jdbc.queryForObject("select id from analysis_result where job_id=? and kind='link'",UUID.class,UUID.fromString(job)); }
    private JsonNode job(String id) throws Exception { return json(call("GET","/api/recommendation-jobs/"+id,null).andExpect(status().isOk())); }
    private static Set<String> conclusions(JsonNode job) { return new HashSet<>(job.path("recommendations").valueStream().map(x->x.path("conclusion").asString()).toList()); }
    private Set<UUID> listIds() throws Exception { return ids(json(call("GET","/api/recommendations",null).andExpect(status().isOk())).path("recommendations").valueStream().toList()); }
    private static Set<UUID> ids(List<JsonNode> rows) { var out=new HashSet<UUID>();for(JsonNode row:rows) out.add(UUID.fromString(row.path("id").asString()));return out; }
    private static JsonNode row(List<JsonNode> rows,UUID id) { return rows.stream().filter(x->x.path("id").asString().equals(id.toString())).findFirst().orElseThrow(); }
    private void feedback(UUID id,String action) throws Exception { assertEquals(204,feedbackStatus(id,action)); }
    private int feedbackStatus(UUID id,String action) throws Exception { return call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\""+action+"\"}").andReturn().getResponse().getStatus(); }
}
