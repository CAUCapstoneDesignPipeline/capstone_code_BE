package com.example.capstone.candidate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={"capstone.ai.execution.readiness-cache=0s","capstone.ai.enabled=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW","capstone.ai.execution.required-profiles=fixture","capstone.ai.execution.worker-enabled=false"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(RecommendationApiIntegrationTest.PipelineConfig.class)
class RecommendationApiIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server=server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only",2097152); } catch(Exception e) { throw new IllegalStateException(); } }
    static final PipelineOutput EMPTY=new PipelineOutput(List.of(),List.of(),List.of());
    static final AtomicReference<Function<Work,PipelineOutput>> action=new AtomicReference<>(work->EMPTY);
    @TestConfiguration static class PipelineConfig { @Bean @Primary AnalysisPipeline pipeline() { return work->action.get().apply(work); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url",()->server.baseUri().toString());p.add("capstone.ai.client.service-token",()->"synthetic-token-only");
    }
    @Autowired AnalysisWorker worker;
    @Autowired AnalysisWorkService work;
    @BeforeEach void reset() { action.set(w->EMPTY);server.clearRequests();jdbc.update("update note set analysis_rerequested=false where analysis_rerequested"); }

    @Test void saveRequestPollShowsAtMostFiveCardsAnchoredToRequestedNote() throws Exception {
        UUID a=note("재시도 정책",null,"클라이언트는 응답 시간이 초과되면 요청을 재전송한다."),b=note("멱등성",null,"멱등한 연산은 여러 번 실행해도 결과가 같다."),c=note("인덱스",null,"인덱스는 조회를 빠르게 한다.");
        action.set(w->{
            var results=new ArrayList<JsonNode>();
            for(int i=0;i<6;i++) results.add(result(w,List.of(a,b),"결론"+i,false));
            results.add(result(w,List.of(b,c),"요청 노트가 없는 결론",false));
            results.add(result(w,List.of(a,c),"가설 결론",true));
            return new PipelineOutput(List.of(),List.of(),results);
        });
        JsonNode job=request(a);assertEquals("pending",job.path("status").asString());assertTrue(job.path("outcome").isNull());assertTrue(job.path("recommendations").isEmpty());
        assertEquals(job.path("id").asString(),request(a).path("id").asString());
        ready();assertTrue(worker.runOne());
        JsonNode done=json(call("GET","/api/recommendation-jobs/"+job.path("id").asString(),null).andExpect(status().isOk()));
        assertEquals("completed",done.path("status").asString());assertEquals("RECOMMENDED",done.path("outcome").asString());assertFalse(done.path("completedAt").isNull());
        assertEquals(5,done.path("recommendations").size());
        for(JsonNode card:done.path("recommendations")) {
            assertEquals(a.toString(),card.path("evidenceA").path("noteId").asString());assertEquals("재시도 정책",card.path("evidenceA").path("noteTitle").asString());
            assertEquals(b.toString(),card.path("evidenceB").path("noteId").asString());
            assertEquals("클라이언트는 응답 시간이 초과되면 요청을 재전송한다.",card.path("evidenceA").path("quote").asString());
            assertTrue(card.path("externalKnowledge").isNull());assertEquals(List.of("재시도","멱등성",card.path("conclusion").asString()),mapper.treeToValue(card.path("relatedKeywords"),List.class));
            assertEquals(1,card.path("revision").asInt());assertEquals("current",card.path("freshness").asString());
        }
    }
    @Test void ownershipAndAuthenticationAreEnforced() throws Exception {
        UUID a=note("mine",null,"내 문장이다."),b=note("other",null,"다른 문장이다.");
        action.set(w->new PipelineOutput(List.of(),List.of(),List.of(result(w,List.of(a,b),"결론",false))));
        String job=request(a).path("id").asString();ready();worker.runOne();
        String card=json(call("GET","/api/recommendation-jobs/"+job,null)).path("recommendations").get(0).path("id").asString();
        call("GET","/api/recommendation-jobs/"+job,null,otherBearer).andExpect(status().isNotFound());
        call("POST","/api/notes/"+a+"/recommendation-jobs",null,otherBearer).andExpect(status().isNotFound());
        call("POST","/api/recommendations/"+card+"/feedback","{\"action\":\"understood\"}",otherBearer).andExpect(status().isNotFound());
        call("GET","/api/recommendation-jobs/"+job,null,"invalid").andExpect(status().isUnauthorized());
        call("GET","/api/recommendation-jobs/"+UUID.randomUUID(),null).andExpect(status().isNotFound());
        call("GET","/api/recommendation-jobs/not-a-uuid",null).andExpect(status().isBadRequest());
    }
    @Test void feedbackRecordsGraphDecisionWithoutChangingPageBody() throws Exception {
        UUID a=note("a",null,"첫 근거 문장이다."),b=note("b",null,"둘째 근거 문장이다.");
        action.set(w->new PipelineOutput(List.of(),List.of(),List.of(result(w,List.of(a,b),"이해",false),result(w,List.of(a,b),"앎",false),result(w,List.of(a,b),"모름",false))));
        String job=request(a).path("id").asString();ready();worker.runOne();
        JsonNode cards=json(call("GET","/api/recommendation-jobs/"+job,null)).path("recommendations");assertEquals(3,cards.size());
        String understood=cards.get(0).path("id").asString(),known=cards.get(1).path("id").asString(),confused=cards.get(2).path("id").asString();
        call("POST","/api/recommendations/"+understood+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
        call("POST","/api/recommendations/"+understood+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
        assertEquals(409,call("POST","/api/recommendations/"+understood+"/feedback","{\"action\":\"known\"}").andReturn().getResponse().getStatus());
        assertEquals("accepted",reviewStatus(understood));assertEquals(1,events(understood));
        call("POST","/api/recommendations/"+known+"/feedback","{\"action\":\"known\"}").andExpect(status().isNoContent());assertEquals("accepted",reviewStatus(known));
        assertEquals("already_known",jdbc.queryForObject("select e.learning from analysis_review_event e join analysis_result r on r.id=e.result_id where r.claim_id=?",String.class,UUID.fromString(known)));
        call("POST","/api/recommendations/"+confused+"/feedback","{\"action\":\"confused\"}").andExpect(status().isNoContent());
        assertEquals("unreviewed",reviewStatus(confused));assertEquals(0,events(confused));
        call("POST","/api/recommendations/"+confused+"/feedback","{\"action\":\"confused\"}").andExpect(status().isNoContent());
        call("POST","/api/recommendations/"+confused+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());assertEquals("accepted",reviewStatus(confused));
        JsonNode invalid=json(call("POST","/api/recommendations/"+known+"/feedback","{\"action\":\"maybe\"}").andExpect(status().isBadRequest()));
        assertEquals("action",invalid.path("error").path("details").path("fields").get(0).path("field").asString());
        call("POST","/api/recommendations/"+known+"/feedback","{}").andExpect(status().isBadRequest());
        assertEquals("첫 근거 문장이다.",jdbc.queryForObject("select body from note where id=?",String.class,a));
        assertEquals(0,jdbc.queryForObject("select version from note where id=?",Integer.class,a));
        assertTrue(json(call("GET","/api/recommendation-jobs/"+job,null)).path("recommendations").isEmpty());
    }
    @Test void analysisFailureAndNoRecommendationUseDifferentOutcomes() throws Exception {
        UUID a=note("fail",null,"실패할 문장이다."),b=note("none",null,"추천이 없는 문장이다.");
        action.set(w->{ throw new AiCallException(AiCallException.Reason.INVALID_RESPONSE); });
        String failed=request(a).path("id").asString();ready();worker.runOne();
        JsonNode failure=json(call("GET","/api/recommendation-jobs/"+failed,null));
        assertEquals("completed",failure.path("status").asString());assertEquals("RECOMMENDATION_FAILED",failure.path("outcome").asString());
        assertFalse(failure.toString().contains("INVALID_RESPONSE"));
        action.set(w->EMPTY);
        String empty=request(b).path("id").asString();ready();worker.runOne();
        JsonNode none=json(call("GET","/api/recommendation-jobs/"+empty,null));
        assertEquals("completed",none.path("status").asString());assertEquals("NO_RECOMMENDATIONS",none.path("outcome").asString());
        UUID c=note("timeout",null,"시간 초과 문장이다.");String timeout=request(c).path("id").asString();
        jdbc.update("update analysis_job set deadline=clock_timestamp()-interval '1 second' where id=?",UUID.fromString(timeout));work.expire();
        assertEquals("RECOMMENDATION_FAILED",json(call("GET","/api/recommendation-jobs/"+timeout,null)).path("outcome").asString());
    }
    @Test void supersededJobFollowsContinuationOfSameNote() throws Exception {
        UUID a=note("requested",null,"요청한 문장이다."),b=note("edited",null,"고칠 문장이다.");
        String original=request(a).path("id").asString();Work first=work.claim();assertEquals(UUID.fromString(original),first.id());
        call("PUT","/api/notes/"+b,"{\"title\":\"edited\",\"body\":\"고친 문장이다.\",\"version\":0}").andExpect(status().isOk());
        assertEquals("pending",json(call("GET","/api/recommendation-jobs/"+original,null)).path("status").asString());
        assertTrue(work.resume(null));Work resumed=work.claim();
        assertEquals("pending",json(call("GET","/api/recommendation-jobs/"+original,null)).path("status").asString());
        work.complete(resumed,new PipelineOutput(List.of(),List.of(),List.of(result(resumed,List.of(a,b),"이어 실행 결론",false))));
        JsonNode followed=json(call("GET","/api/recommendation-jobs/"+original,null));
        assertEquals(original,followed.path("id").asString());assertEquals("RECOMMENDED",followed.path("outcome").asString());
        assertEquals("고친 문장이다.",followed.path("recommendations").get(0).path("evidenceB").path("quote").asString());
    }
    @Test void aiUnavailableRejectsRequestWithoutCreatingJob() throws Exception {
        UUID a=note("off",null,"꺼진 문장이다.");
        server.enqueue(new ScriptedAiServer.Reply(503,"{\"error\":{\"code\":\"UNAVAILABLE\"}}",Map.of()));
        JsonNode error=json(call("POST","/api/notes/"+a+"/recommendation-jobs",null).andExpect(status().isServiceUnavailable()));
        assertEquals("AI_UNAVAILABLE",error.path("error").path("code").asString());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_job where note_id=?",Integer.class,a));
    }
    @Test void reanalysisKeepsCardIdForSameConclusionAndMovesToNewClaimWhenItChanges() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        List<String> path=List.of("재시도","멱등성","중복 방지");
        JsonNode first=run(a,w->List.of(result(w,List.of(a,b),"결론",false,path),result(w,List.of(a,b),"다른 경로",false,List.of("재시도","캐시","중복 방지"))));
        assertEquals(2,first.size());assertNotEquals(first.get(0).path("id").asString(),first.get(1).path("id").asString());
        String id=(first.get(0).path("conclusion").asString().equals("결론")?first.get(0):first.get(1)).path("id").asString();
        JsonNode same=run(a,w->List.of(result(w,List.of(a,b),"결론",false,List.of(" 재시도","멱등성 ","중복  방지"))));
        assertEquals(id,same.get(0).path("id").asString());assertEquals(1,same.get(0).path("revision").asInt());assertEquals("current",same.get(0).path("freshness").asString());
        JsonNode changed=run(a,w->List.of(result(w,List.of(a,b),"바뀐 결론",false,path)));
        // 같은 지문이 다른 결론으로 오면 새 주장(새 id)이 되고, 옛 결론은 다른 카드로 되살아나지 않는다. revision은 지문의 것을 이어 간다
        JsonNode revised=changed.valueStream().filter(c->c.path("conclusion").asString().equals("바뀐 결론")).findFirst().orElseThrow();
        assertNotEquals(id,revised.path("id").asString());assertEquals(2,revised.path("revision").asInt());
        assertEquals(2,changed.size());assertTrue(changed.valueStream().noneMatch(c->c.path("conclusion").asString().equals("결론")));
    }
    @Test void knownFingerprintIsNotRecommendedAgain() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        JsonNode first=run(a,w->List.of(result(w,List.of(a,b),"이미 아는 결론",false)));
        call("POST","/api/recommendations/"+first.get(0).path("id").asString()+"/feedback","{\"action\":\"known\"}").andExpect(status().isNoContent());
        action.set(w->new PipelineOutput(List.of(),List.of(),List.of(result(w,List.of(a,b),"이미 아는 결론",false))));
        String job=request(a).path("id").asString();ready();worker.runOne();
        JsonNode again=json(call("GET","/api/recommendation-jobs/"+job,null));
        assertTrue(again.path("recommendations").isEmpty());assertEquals("NO_RECOMMENDATIONS",again.path("outcome").asString());
    }
    @Test void cardMissingFromReanalysisStaysAnswerableWhileItsSentencesRemain() throws Exception {
        UUID a=note("a",null,"남길 문장이다. 지울 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        List<String> kept=List.of("가","나","다"),dropped=List.of("가","라","다");
        action.set(w->new PipelineOutput(List.of(),List.of(),List.of(result(w,List.of(a,b),"남는 결론",false,kept),result(w,List.of(a,b),"빠진 결론",false,dropped))));
        String old=request(a).path("id").asString();ready();worker.runOne();
        JsonNode latest=run(a,w->List.of(result(w,List.of(a,b),"남는 결론",false,kept)));
        // 재분석에서 다시 나오지 않은 추천도 근거 문장이 본문에 있으면 새 작업과 옛 작업 모두에 current로 남는다.
        assertEquals(List.of("남는 결론","빠진 결론"),conclusions(latest));
        assertEquals(List.of("남는 결론","빠진 결론"),conclusions(json(call("GET","/api/recommendation-jobs/"+old,null)).path("recommendations")));
        JsonNode dropped0=null,kept0=null;for(JsonNode card:latest) { assertEquals("current",card.path("freshness").asString());if(card.path("conclusion").asString().equals("빠진 결론")) dropped0=card;else kept0=card; }
        assertEquals("stale",jdbc.queryForObject("select freshness from analysis_result where claim_id=?",String.class,UUID.fromString(dropped0.path("id").asString())));
        call("POST","/api/recommendations/"+dropped0.path("id").asString()+"/feedback","{\"action\":\"confused\"}").andExpect(status().isNoContent());

        // 근거 문장이 사라지면 답 대기 추천은 조용히 빠지고, 답하면 409로 기록하지 않는다.
        call("PUT","/api/notes/"+a,"{\"title\":\"a\",\"body\":\"남김 없이 바꾼 본문이다.\",\"version\":0}").andExpect(status().isOk());
        assertTrue(json(call("GET","/api/recommendation-jobs/"+old,null)).path("recommendations").isEmpty());
        assertTrue(json(call("GET","/api/recommendations",null)).path("recommendations").isEmpty());
        for(String answer:List.of("understood","known","confused")) {
            JsonNode error=json(call("POST","/api/recommendations/"+kept0.path("id").asString()+"/feedback","{\"action\":\""+answer+"\"}").andExpect(status().isConflict()));
            assertEquals("RECOMMENDATION_STALE",error.path("error").path("code").asString());assertEquals("evidence_lost",error.path("error").path("details").path("freshness").asString());
        }
        assertEquals(0,jdbc.queryForObject("select count(*) from recommendation_feedback f join analysis_result r on r.id=f.result_id where r.claim_id=?",Integer.class,UUID.fromString(kept0.path("id").asString())));
        assertEquals("unreviewed",reviewStatus(kept0.path("id").asString()));

        // 문장을 되돌리면 다시 카드로 나오고 답할 수 있다. 저장된 freshness가 evidence_lost여도 지금 본문으로 정한다.
        call("PUT","/api/notes/"+a,"{\"title\":\"a\",\"body\":\"남길 문장이다. 지울 문장이다.\",\"version\":1}").andExpect(status().isOk());
        assertEquals("evidence_lost",jdbc.queryForObject("select freshness from analysis_result where claim_id=? order by created_at desc limit 1",String.class,UUID.fromString(kept0.path("id").asString())));
        assertEquals(List.of("남는 결론","빠진 결론"),conclusions(json(call("GET","/api/recommendation-jobs/"+old,null)).path("recommendations")));
        call("POST","/api/recommendations/"+kept0.path("id").asString()+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
    }
    @Test void bothEvidenceNotesShowTheCardAndListGivesStatusAndTopics() throws Exception {
        UUID os=topic("운영체제");
        UUID child=UUID.fromString(json(call("POST","/api/topics","{\"name\":\"메모리\",\"parentId\":\""+os+"\"}").andExpect(status().isCreated())).path("id").asString());
        UUID a=note("페이징",child,"페이지 테이블은 가상 주소를 바꾼다."),b=note("메모",null,"주제 없이 적은 메모다."),c=note("다른",null,"다른 노트의 문장이다.");
        JsonNode cards=run(a,w->List.of(result(w,List.of(a,b),"이어짐",false),result(w,List.of(a,c),"모름",false)));
        String linked=cards.get(0).path("conclusion").asString().equals("이어짐")?cards.get(0).path("id").asString():cards.get(1).path("id").asString();
        String confused=cards.get(0).path("id").asString().equals(linked)?cards.get(1).path("id").asString():cards.get(0).path("id").asString();
        call("POST","/api/recommendations/"+confused+"/feedback","{\"action\":\"confused\"}").andExpect(status().isNoContent());

        // b 노트의 작업은 추천을 내지 않았지만, b가 근거인 추천이 evidenceA=b로 돌려져 나온다.
        JsonNode fromB=run(b,w->List.of());
        assertEquals(1,fromB.size());assertEquals(linked,fromB.get(0).path("id").asString());
        assertEquals(b.toString(),fromB.get(0).path("evidenceA").path("noteId").asString());assertEquals(a.toString(),fromB.get(0).path("evidenceB").path("noteId").asString());

        JsonNode list=json(call("GET","/api/recommendations",null).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control","no-store"))).path("recommendations");
        assertEquals(2,list.size());
        JsonNode item=list.valueStream().filter(i->i.path("id").asString().equals(linked)).findFirst().orElseThrow();
        assertEquals("pending",item.path("status").asString());assertEquals("current",item.path("freshness").asString());
        assertEquals(a.toString(),item.path("evidenceA").path("noteId").asString());
        assertEquals(os.toString(),item.path("topicA").path("id").asString());assertEquals("운영체제",item.path("topicA").path("name").asString());
        assertEquals("none",item.path("topicB").path("id").asString());assertEquals("미분류",item.path("topicB").path("name").asString());
        assertEquals("confused",list.valueStream().filter(i->i.path("id").asString().equals(confused)).findFirst().orElseThrow().path("status").asString());
        assertTrue(json(call("GET","/api/recommendations",null,otherBearer)).path("recommendations").isEmpty());

        call("POST","/api/recommendations/"+linked+"/feedback","{\"action\":\"known\"}").andExpect(status().isNoContent());
        assertEquals(List.of(confused),json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().map(i->i.path("id").asString()).toList());
    }
    @Test void recommendationWhosePremisesSkipTheRequestedNoteIsStillListed() throws Exception {
        // 도출은 작업의 모든 문서를 받으므로, a를 분석해도 전제가 b·c에서만 나온 결과가 생긴다(#198).
        UUID a=note("요청",null,"요청한 노트의 문장이다."),b=note("둘째",null,"둘째 노트의 문장이다."),c=note("셋째",null,"셋째 노트의 문장이다.");
        JsonNode fromA=run(a,w->List.of(result(w,List.of(b,c),"다른 두 노트의 결론",false)));
        assertTrue(fromA.isEmpty());
        JsonNode list=json(call("GET","/api/recommendations",null)).path("recommendations");
        assertEquals(1,list.size());
        JsonNode item=list.get(0);
        assertEquals(java.util.Set.of(b.toString(),c.toString()),java.util.Set.of(item.path("evidenceA").path("noteId").asString(),item.path("evidenceB").path("noteId").asString()));
        // 근거 노트 두 쪽 모두의 카드에 그 노트를 근거 A로 돌려 나온다
        for(UUID side:List.of(b,c)) {
            JsonNode cards=run(side,w->List.of());
            assertEquals(1,cards.size());assertEquals(side.toString(),cards.get(0).path("evidenceA").path("noteId").asString());
        }
        call("POST","/api/recommendations/"+item.path("id").asString()+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
        assertTrue(json(call("GET","/api/recommendations",null)).path("recommendations").isEmpty());
    }
    @Test void sameNotePairAndConclusionIsOneClaimAndOneAnswerCoversItsFingerprints() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        // 경로가 달라 지문은 셋이지만 노트 쌍과 결론(공백·대소문자만 다름)이 같아 주장은 하나다
        JsonNode cards=run(a,w->List.of(result(w,List.of(a,b),"Hash table로 검색을 구현한다.",false,List.of("가","나")),
                result(w,List.of(a,b),"  hash  Table로 검색을 구현한다. ",false,List.of("가","다")),
                result(w,List.of(a,b),"다른 결론이다.",false,List.of("가","라"))));
        assertEquals(3,jdbc.queryForObject("select count(distinct recommendation_id) from analysis_result where user_id=?",Integer.class,userId));
        assertEquals(2,cards.size());
        String claim=cards.valueStream().filter(c->!c.path("conclusion").asString().equals("다른 결론이다.")).findFirst().orElseThrow().path("id").asString();
        assertEquals(2,json(call("GET","/api/recommendations",null)).path("recommendations").size());
        assertEquals(0,json(call("GET","/api/recommendations",null)).path("recommendations").get(0).path("answeredSameNotes").asInt());
        call("POST","/api/recommendations/"+claim+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
        // 같은 노트 쌍에 남은 주장은 이미 답한 주장이 하나 있다고 알린다
        JsonNode rest=json(call("GET","/api/recommendations",null)).path("recommendations");
        assertEquals(1,rest.size());assertEquals(1,rest.get(0).path("answeredSameNotes").asInt());
        // 같은 주장의 새 결과가 다른 경로(새 지문)로 나와도 카드로 올리지 않는다
        JsonNode again=run(a,w->List.of(result(w,List.of(a,b),"HASH TABLE로 검색을 구현한다.",false,List.of("가","마"))));
        assertEquals(List.of("다른 결론이다."),conclusions(again));
        // 같은 주장에 다른 최종 답은 409다. 예전 지문 id로 보내도 같은 주장의 답으로 본다
        String fingerprint=jdbc.queryForObject("select recommendation_id::text from analysis_result where claim_id=? order by created_at limit 1",String.class,UUID.fromString(claim));
        assertEquals(409,call("POST","/api/recommendations/"+fingerprint+"/feedback","{\"action\":\"known\"}").andReturn().getResponse().getStatus());
        call("POST","/api/recommendations/"+fingerprint+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
    }
    @Test void resultsWithoutPathKeepOneFingerprintAcrossReanalysis() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다."),c=note("c",null,"세 번째 노트 문장이다.");
        // 경로 없는 결과의 identity는 실행마다 다르다(여기서는 결과 id로 만든다). 지문은 주장 키로 만들어 같게 남는다
        String first=run(a,w->List.of(result(w,List.of(a,b),"경로 없는 결론",false,List.of()))).get(0).path("id").asString();
        String second=run(b,w->List.of(result(w,List.of(a,b),"경로 없는 결론",false,List.of()))).get(0).path("id").asString();
        assertEquals(first,second);
        assertEquals(1,jdbc.queryForObject("select count(distinct recommendation_id) from analysis_result where user_id=?",Integer.class,userId));
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_result where user_id=?",Integer.class,userId));
        assertEquals(1,json(call("GET","/api/recommendations",null)).path("recommendations").size());
    }
    @Test void claimKeyInJavaMatchesTheMigrationFunction() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        // 탭·여러 칸 공백, 앞뒤 공백, ASCII 대문자, 비ASCII 대문자(É), 분해형 한글(ᄀ+ᅡ)
        String conclusion=" \tHash  Table로\nÉTUDE \u1100\u1161 검색 ";
        run(a,w->List.of(result(w,List.of(a,b),conclusion,false,List.of("가"))));
        var row=jdbc.queryForMap("select claim_sha256,recommendation_claim_sha256(id) recomputed,claim_id::text claim_id from analysis_result where user_id=?",userId);
        assertEquals(row.get("claim_sha256"),row.get("recomputed"));
        assertEquals(com.example.capstone.analysis.repository.AnalysisResultRepository.claimId((String)row.get("claim_sha256")).toString(),row.get("claim_id"));
        assertEquals(row.get("claim_sha256"),com.example.capstone.analysis.repository.AnalysisResultRepository.claimSha256(userId,new java.util.TreeSet<>(List.of(a.toString(),b.toString())),"hash table로 ÉTUDE 가 검색"));
    }
    @Test void mixedAnswersOnOneClaimFollowTheFirstFinalAnswer() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        run(a,w->List.of(result(w,List.of(a,b),"같은 결론",false,List.of("가")),result(w,List.of(a,b),"같은 결론",false,List.of("나"))));
        // 주장으로 묶기 전에 지문마다 따로 받은 답: 먼저 이해함, 나중에 알고 있던 내용
        List<UUID> results=jdbc.queryForList("select id from analysis_result where user_id=? order by recommendation_id",UUID.class,userId);
        jdbc.update("insert into recommendation_feedback(id,user_id,result_id,action,created_at) values(?,?,?,'understood',now()-interval '1 minute')",UUID.randomUUID(),userId,results.get(0));
        jdbc.update("insert into recommendation_feedback(id,user_id,result_id,action) values(?,?,?,'known')",UUID.randomUUID(),userId,results.get(1));
        String claim=jdbc.queryForObject("select claim_id::text from analysis_result where id=?",String.class,results.get(0));
        assertTrue(json(call("GET","/api/recommendations",null)).path("recommendations").isEmpty());
        call("POST","/api/recommendations/"+claim+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
        assertEquals(409,call("POST","/api/recommendations/"+claim+"/feedback","{\"action\":\"known\"}").andReturn().getResponse().getStatus());
    }
    @Test void migrationMovesOnlyKnownFeedbackRejectionsToAccepted() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        JsonNode cards=run(a,w->List.of(result(w,List.of(a,b),"알던 결론",false),result(w,List.of(a,b),"틀린 결론",false)));
        String known=cards.get(0).path("conclusion").asString().equals("알던 결론")?cards.get(0).path("id").asString():cards.get(1).path("id").asString();
        String wrong=cards.get(0).path("id").asString().equals(known)?cards.get(1).path("id").asString():cards.get(0).path("id").asString();
        // V17 전에는 알고 있던 내용을 거절 검토(reject, already_known)로 남겼다. 그 기록과, 다른 이유로 거절한 결과 하나를 만든다.
        reject(known,"already_known","recommendation-feedback:"+known+":known");
        jdbc.update("insert into recommendation_feedback(id,user_id,result_id,action) select ?,user_id,id,'known' from analysis_result where claim_id=?",UUID.randomUUID(),UUID.fromString(known));
        reject(wrong,"wrong","developer-review:"+wrong);
        assertEquals("rejected",reviewStatus(known));
        String sql=new String(getClass().getResourceAsStream("/db/migration/V17__recommendation_known_accepted.sql").readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        jdbc.execute(sql);
        assertEquals("accepted",reviewStatus(known));assertEquals("rejected",reviewStatus(wrong));
    }
    private void reject(String id,String reason,String key) {
        jdbc.update("""
            insert into analysis_review_event(id,user_id,result_id,revision,action,reason,learning,idempotency_key,request_sha256)
            select ?,user_id,id,revision+1,'reject',?,?,?,? from analysis_result where claim_id=?""",
            UUID.randomUUID(),reason,"already_known".equals(reason)?"already_known":null,key,AiResponseValidator.hash(key),UUID.fromString(id));
        jdbc.update("update analysis_result set review_status='rejected',revision=revision+1 where claim_id=?",UUID.fromString(id));
    }
    private static List<String> conclusions(JsonNode cards) { return cards.valueStream().map(c->c.path("conclusion").asString()).sorted().toList(); }
    @Test void chatStreamsAnswerUsingCardAsBackgroundWithoutStoringConversation() throws Exception {
        UUID a=note("재시도 정책",null,"클라이언트는 응답 시간이 초과되면 요청을 재전송한다."),b=note("멱등성",null,"멱등한 연산은 여러 번 실행해도 결과가 같다.");
        String card=run(a,w->List.of(result(w,List.of(a,b),"쓰기 요청을 멱등하게 설계해야 한다.",false))).get(0).path("id").asString();
        server.enqueue(new ScriptedAiServer.Reply(200,"event: start\ndata: {\"model\":\"m\"}\n\nevent: thinking\ndata: {}\n\nevent: delta\ndata: {\"text\":\"쉽게 말하면\"}\n\nevent: done\ndata: {\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":3}}\n\n",Map.of("Content-Type","text/event-stream")));
        String conversation=UUID.randomUUID().toString();
        var started=call("POST","/api/recommendations/"+card+"/chat","{\"conversationId\":\""+conversation+"\",\"messages\":[{\"role\":\"user\",\"content\":\"무슨 뜻이야?\"}]}")
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        started.getAsyncResult(10000);
        String stream=started.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(stream.contains("event:delta"));assertTrue(stream.contains("쉽게 말하면"));assertTrue(stream.contains("event:done"));assertTrue(stream.contains(conversation));
        assertFalse(stream.contains("thinking"));assertFalse(stream.contains("inputTokens"));assertFalse(stream.contains("\"model\""));
        assertEquals("no",started.getResponse().getHeader("X-Accel-Buffering"));
        var sent=chatRequest(conversation);assertNull(sent.attemptId());
        JsonNode body=mapper.readTree(sent.body());
        assertEquals("쓰기 요청을 멱등하게 설계해야 한다.",body.path("knowledge").path("conclusion").asString());
        assertEquals("재시도 정책",body.path("knowledge").path("evidence").get(0).path("note").asString());
        assertEquals("멱등한 연산은 여러 번 실행해도 결과가 같다.",body.path("knowledge").path("evidence").get(1).path("text").asString());
        assertEquals("무슨 뜻이야?",body.path("messages").get(0).path("content").asString());assertTrue(body.path("stream").asBoolean());
    }
    @Test void chatRejectsForeignInvalidOversizedAndDisabledRequests() throws Exception {
        UUID a=note("a",null,"요청 노트 문장이다."),b=note("b",null,"다른 노트 문장이다.");
        String card=run(a,w->List.of(result(w,List.of(a,b),"결론",false))).get(0).path("id").asString(),ask="{\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}]}";
        call("POST","/api/recommendations/"+card+"/chat",ask,otherBearer).andExpect(status().isNotFound());
        call("POST","/api/recommendations/"+card+"/chat","{\"messages\":[{\"role\":\"assistant\",\"content\":\"먼저 말함\"}]}").andExpect(status().isBadRequest());
        call("POST","/api/recommendations/"+card+"/chat","{\"messages\":[]}").andExpect(status().isBadRequest());
        server.enqueue(new ScriptedAiServer.Reply(413,"{\"error\":{\"code\":\"INPUT_TOO_LARGE\"}}",Map.of()));
        assertEquals("CHAT_INPUT_TOO_LARGE",json(call("POST","/api/recommendations/"+card+"/chat",ask).andExpect(status().isPayloadTooLarge())).path("error").path("code").asString());
        server.enqueue(new ScriptedAiServer.Reply(503,"{\"error\":{\"code\":\"SERVICE_UNAVAILABLE\"}}",Map.of()));
        JsonNode off=json(call("POST","/api/recommendations/"+card+"/chat",ask).andExpect(status().isServiceUnavailable()));
        assertEquals("AI_UNAVAILABLE",off.path("error").path("code").asString());assertEquals("CHAT_DISABLED",off.path("error").path("details").path("reason").asString());
    }
    private ScriptedAiServer.RecordedRequest chatRequest(String conversation) throws InterruptedException {
        while(true) { var request=server.takeRequest(java.time.Duration.ofSeconds(5));if(request.path().endsWith("/chat") && new String(request.body(),java.nio.charset.StandardCharsets.UTF_8).contains(conversation)) return request; }
    }
    private JsonNode run(UUID note,Function<Work,List<JsonNode>> results) throws Exception {
        action.set(w->new PipelineOutput(List.of(),List.of(),results.apply(w)));
        String job=request(note).path("id").asString();ready();assertTrue(worker.runOne());
        return json(call("GET","/api/recommendation-jobs/"+job,null)).path("recommendations");
    }
    private JsonNode request(UUID note) throws Exception { ready();return json(call("POST","/api/notes/"+note+"/recommendation-jobs",null).andExpect(status().isAccepted())); }
    private void ready() { server.enqueue(new ScriptedAiServer.Reply(200,"{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"fixture\"]}",Map.of())); }
    private String reviewStatus(String id) { return jdbc.queryForObject("select review_status from analysis_result where claim_id=? order by created_at desc,id desc limit 1",String.class,UUID.fromString(id)); }
    private int events(String id) { return jdbc.queryForObject("select count(*) from analysis_review_event e join analysis_result r on r.id=e.result_id where r.claim_id=?",Integer.class,UUID.fromString(id)); }
    private ObjectNode result(Work job,List<UUID> notes,String conclusion,boolean hypothesis) { return result(job,notes,conclusion,hypothesis,List.of("재시도","멱등성",conclusion)); }
    private ObjectNode result(Work job,List<UUID> notes,String conclusion,boolean hypothesis,List<String> labels) {
        ObjectNode r=mapper.createObjectNode();UUID id=UUID.randomUUID();r.put("id",id.toString());r.put("ref",id.toString());r.put("identitySha256",AiResponseValidator.hash(id.toString()));r.put("kind","graph");r.put("conclusion",conclusion);r.putArray("conditions");r.putArray("trace");
        ObjectNode detail=r.putObject("detail");detail.put("hypothesis",hypothesis);var concepts=detail.putObject("path").putArray("concepts");
        for(String label:labels) concepts.addObject().put("conceptId",UUID.randomUUID().toString()).put("label",label);
        r.put("derivationStatus","conclusion");r.put("soundness","sound");r.putArray("dependsOn");
        var novelty=r.putArray("noveltyNoteIds");var evidence=r.putArray("evidence");
        for(UUID note:notes) {
            JsonNode doc=job.documents().stream().filter(d->d.path("noteId").asString().equals(note.toString())).findFirst().orElseThrow();
            novelty.add(note.toString());var e=evidence.addObject();e.set("snapshotId",doc.path("snapshotId"));e.put("claimRef","c"+notes.indexOf(note));e.put("startOffset",0);e.put("endOffset",doc.path("body").asString().length());e.put("quote",doc.path("body").asString());
        }
        return r;
    }
}
