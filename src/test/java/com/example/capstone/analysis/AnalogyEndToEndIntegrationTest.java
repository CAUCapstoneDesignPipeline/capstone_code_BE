package com.example.capstone.analysis;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.service.AnalogyIndexService;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalogyWorker;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.mcp.McpIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 비슷한 개념 추천을 흐름부터 조회까지 진짜 저장소(AnalogyResultRepository)로 잇는다(#207, docs #55).
 * 합성 AI와 실제 분석 worker가 분석 작업을 완료하고 추천 전용 worker가 그 추천 실행을 돌린다(docs #69). 일반 결과가 카드보다 먼저 게시되는지, 흐름이 넘긴 카드가 추천 작업 조회·목록·답하기·그래프 v2에 계약의 모양으로 나오는지,
 * 다시 분석해도 카드 id가 유지되고 이미 정리된 문단 쌍은 다시 쓰지 않는지, 꺼진 계정의 응답이 그 결과가 없을 때와 같은지 본다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.analogy.readiness-cache=0s","capstone.ai.client.retry-base=0s",
        "capstone.ai.external-knowledge.enabled=true","capstone.mcp.enabled=true","capstone.mcp.write-enabled=true","capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalogyEndToEndIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { Path path=Files.createTempFile("synthetic-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorker worker;
    @Autowired AnalogyWorker analogyWorker;
    @Autowired AiPipelineConfiguration configuration;
    @Autowired AnalysisWorkService work;
    @Autowired AnalogyIndexService index;

    @BeforeEach void reset() {
        server.mode="normal";server.requests.clear();server.paths.clear();server.analogy.reset();server.analogyReady=true;
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
        jdbc.update("delete from analysis_analogy_run where status in ('queued','running')");
        // 앞 테스트의 노트는 색인된 것으로 표시하고 외부 지식 대기열을 비워, 한가할 때 채우기가 이번 테스트의 노트만 고르게 한다.
        jdbc.update("""
            insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status)
            select n.id,n.user_id,n.version,encode(sha256(convert_to(n.body,'UTF8')),'hex'),'analogy-segment-1','embeddings-bge-m3-1','ready' from note n
            on conflict(note_id) do update set note_version=excluded.note_version,body_sha256=excluded.body_sha256,status='ready',attempts=0
            """);
        jdbc.update("delete from recommendation_external_knowledge");
        jdbc.update("update feature_flag set enabled=true where key='graph_v2'");
        flag(true,"all");
    }

    @Test void 흐름의_카드가_결론_카드_뒤에_계약의_모양으로_나오고_답하기와_그래프로_이어진다() throws Exception {
        UUID network=topic("네트워크"),os=topic("운영체제");
        UUID a=note("A",network,AnalogyFlowIntegrationTest.body("A>B","독점","상한")),b=note("B",os,AnalogyFlowIntegrationTest.body("B>C","독점","상한"));
        drainIdle();
        UUID job=submit(a);run(job);
        assertFalse(configuration.quarantined());

        JsonNode view=job(job);
        assertEquals("RECOMMENDED",view.path("outcome").asString());
        List<String> kinds=view.path("recommendations").valueStream().map(c->c.path("kind").asString()).toList();
        assertTrue(kinds.contains("conclusion"),kinds.toString());
        assertEquals(kinds.indexOf("analogy"),kinds.size()-1,"새 결론 카드 뒤에 비슷한 개념 카드 한 장: "+kinds);
        List<JsonNode> cards=analogies(view);assertEquals(1,cards.size());
        String aBody=body(a),bBody=body(b);
        Set<String> headings=new HashSet<>();
        for(JsonNode card:cards) {
            assertEquals(List.of("id","revision","freshness","evidenceA","evidenceB","externalKnowledge","conclusion","relatedKeywords","kind","analogy"),fields(card));
            assertEquals(1,card.path("revision").asInt());assertEquals("current",card.path("freshness").asString());
            assertTrue(card.path("externalKnowledge").isNull());assertTrue(card.path("relatedKeywords").isEmpty());
            JsonNode analogy=card.path("analogy");
            assertEquals(analogy.path("idea").asString(),card.path("conclusion").asString());assertFalse(analogy.path("difference").asString().isBlank());
            // A는 요청 노트, B는 다른 주제의 노트. 근거 위치는 지금 본문과 글자 그대로 맞는다.
            assertEquals(a.toString(),card.path("evidenceA").path("noteId").asString());assertEquals(b.toString(),card.path("evidenceB").path("noteId").asString());
            assertEquals("A",card.path("evidenceA").path("noteTitle").asString());assertEquals("B",card.path("evidenceB").path("noteTitle").asString());
            assertSpan(aBody,card.path("evidenceA"));assertSpan(bBody,card.path("evidenceB"));
            assertEquals(2,analogy.path("mappings").size());
            assertEquals(card.path("evidenceA"),analogy.path("mappings").get(0).path("evidenceA"));assertEquals(card.path("evidenceB"),analogy.path("mappings").get(0).path("evidenceB"));
            for(JsonNode mapping:analogy.path("mappings")) { assertSpan(aBody,mapping.path("evidenceA"));assertSpan(bBody,mapping.path("evidenceB")); }
            assertEquals(analogy.path("headingPathA"),analogy.path("headingPathB"),"합성 AI는 같은 표지 단어의 절끼리 고른다");
            headings.add(analogy.path("headingPathA").toString());
        }
        assertTrue(Set.of("[\"독점 절\"]","[\"상한 절\"]").containsAll(headings));
        // 저장 행은 흐름이 넘긴 위치 키·글 해시 그대로다.
        for(var row:jdbc.queryForList("select a_note_id,a_position_key,a_text_sha256,b_note_id,b_position_key,b_text_sha256 from analysis_analogy where job_id=?",job)) {
            assertEquals(a,row.get("a_note_id"));assertEquals(b,row.get("b_note_id"));
            assertEquals(row.get("a_position_key"),jdbc.queryForObject("select position_key from note_paragraph where note_id=? and text_sha256=?",String.class,a,row.get("a_text_sha256")));
            assertEquals(row.get("b_position_key"),jdbc.queryForObject("select position_key from note_paragraph where note_id=? and text_sha256=?",String.class,b,row.get("b_text_sha256")));
        }
        assertEquals(List.of("completed","1"),run(job,"status","cards"));
        // 외부 지식 대기열에는 새 결론 카드만 들어간다.
        assertTrue(jdbc.queryForObject("select count(*) from recommendation_external_knowledge k join analysis_result r on r.id=k.result_id where r.job_id=?",Integer.class,job)>0);
        assertEquals(0,jdbc.queryForObject("select count(*) from recommendation_external_knowledge k join analysis_result r on r.id=k.result_id where r.kind='analogy'",Integer.class));

        // 목록의 대표 카드는 작업 조회와 같고 주제는 최상위 주제다.
        UUID first=UUID.fromString(cards.getFirst().path("id").asString());
        Map<String,JsonNode> listed=new LinkedHashMap<>();
        for(JsonNode item:json(call("GET","/api/recommendations",null).andExpect(status().isOk())).path("recommendations"))
            if(item.path("kind").asString().equals("analogy")) listed.put(item.path("id").asString(),item);
        assertEquals(Set.of(first.toString()),listed.keySet());
        for(JsonNode item:listed.values()) {
            assertEquals("pending",item.path("status").asString());
            assertEquals(network.toString(),item.path("topicA").path("id").asString());assertEquals(os.toString(),item.path("topicB").path("id").asString());
        }
        // 이해가 안 됨은 답 대기로 남고, 이해함은 그래프 v2의 연결이 된다.
        assertEquals(204,feedback(first,"confused"));
        assertEquals(List.of(first.toString()),analogies(json(call("GET","/api/recommendations",null))).stream().map(x->x.path("id").asString()).toList());
        assertEquals(204,feedback(first,"understood"));
        assertEquals(409,feedback(first,"known"));
        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()));
        JsonNode bridge=graph.path("bridges").valueStream().filter(x->x.path("id").asString().equals(first.toString())).findFirst().orElseThrow();
        assertEquals("analogy",bridge.path("kind").asString());assertEquals("understood",bridge.path("status").asString());assertFalse(bridge.path("evidenceLost").asBoolean());
        assertTrue(bridge.path("crossTopic").asBoolean());assertSpan(aBody,bridge.path("a").path("evidence"));
        assertTrue(analogies(json(call("GET","/api/recommendations",null))).isEmpty());
    }

    @Test void 분석_작업은_추천보다_먼저_완료돼_일반_결과가_보이고_카드는_추천_실행이_끝난_뒤에_따로_게시된다() throws Exception {
        UUID a=pair("A>B","독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        // 완료와 대기 행은 한 트랜잭션에서 커밋된다(두 행의 xmin이 같다).
        assertEquals(jdbc.queryForObject("select xmin::text from analysis_job where id=?",String.class,job),
                jdbc.queryForObject("select xmin::text from analysis_analogy_run where job_id=?",String.class,job));
        assertEquals("queued",jdbc.queryForObject("select status from analysis_analogy_run where job_id=?",String.class,job));
        assertEquals("pending",job(job).path("analogyStatus").asString(),"대기 중인 실행");
        server.analogy.blockPath="/analogy/mappings";server.analogy.entered=new java.util.concurrent.CountDownLatch(1);server.analogy.release=new java.util.concurrent.CountDownLatch(1);
        try(var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,java.util.concurrent.TimeUnit.SECONDS));
            // 추천의 AI 응답을 붙잡아 둔 동안: 작업은 succeeded이고 추천 작업 조회는 완료와 새 결론 카드를 준다. 비슷한 개념 카드는 아직 없다.
            assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
            JsonNode during=job(job);
            assertEquals("completed",during.path("status").asString());
            assertTrue(during.path("recommendations").valueStream().anyMatch(c->c.path("kind").asString().equals("conclusion")),during.toString());
            assertTrue(analogies(during).isEmpty());
            assertEquals("pending",during.path("analogyStatus").asString(),"돌고 있는 실행");
            assertEquals(List.of("running"),List.of(run(job,"status").getFirst()));
            assertEquals(0,analogyRows());
            server.analogy.release.countDown();
            assertTrue(future.get(30,java.util.concurrent.TimeUnit.SECONDS));
        } finally { server.analogy.release.countDown(); }
        assertEquals(List.of("completed","1"),run(job,"status","cards"));
        assertEquals(1,analogies(job(job)).size(),"카드는 추천 실행이 끝난 뒤에 게시된다");
        assertEquals("completed",job(job).path("analogyStatus").asString());
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where job_id=? and kind='analogy'",Integer.class,job),"카드는 그 작업의 결과로 붙는다");
    }

    @Test void 같은_노트를_다시_분석해도_카드_id가_유지되고_반대쪽_노트에서_찾아도_같은_카드다() throws Exception {
        UUID a=pair("독점","상한"),b=other();
        UUID first=submit(a);run(first);
        Set<String> ids=ids(analogies(job(first)));assertEquals(1,ids.size());
        server.paths.clear();
        UUID second=submit(a);run(second);
        assertEquals(ids,ids(analogies(job(second))));
        assertEquals(0,count("/analogy/mappings"));
        assertEquals(List.of("completed","0","0"),run(second,"status","attempts","cards"),"답 대기 카드가 살아 있고 글이 그대로인 쌍은 다시 쓰지 않는다");
        assertEquals(1,analogyRows());
        // B를 분석하면 같은 문단 쌍이라 같은 카드이고, A·B는 요청한 노트(B) 기준으로 돈다.
        UUID third=submit(b);run(third);
        List<JsonNode> flipped=analogies(job(third));
        assertEquals(ids,ids(flipped));
        for(JsonNode card:flipped) assertEquals(b.toString(),card.path("evidenceA").path("noteId").asString());
        assertEquals(1,analogyRows());
    }

    @Test void 최종_답을_받은_쌍은_다시_쓰지_않고_빈자리도_차지하지_않으며_답_대기_카드는_그대로_남는다() throws Exception {
        UUID a=distinctCounterparts("개요","독점","상한","선점","경쟁");
        UUID first=submit(a);run(first);
        assertEquals(List.of("completed","3","3"),run(first,"status","attempts","cards"));
        Map<String,UUID> byHeading=byHeading(analogies(job(first)));
        assertEquals(Set.of("독점 절","상한 절","선점 절"),byHeading.keySet());
        assertEquals(204,feedback(byHeading.get("독점 절"),"understood"));assertEquals(204,feedback(byHeading.get("상한 절"),"known"));
        assertEquals(204,feedback(byHeading.get("선점 절"),"confused"));
        server.paths.clear();
        UUID second=submit(a);run(second);
        // 남은 빈자리 둘(이해가 안 됨만 남긴 카드 하나가 답 대기)에 처음 보는 쌍 하나만 쓴다. 정리된 세 쌍은 대응을 부르지 않는다.
        assertEquals(1,count("/analogy/mappings"));
        assertEquals(List.of("completed","1","1"),run(second,"status","attempts","cards"));
        Map<String,UUID> now=byHeading(analogies(job(second)));
        assertEquals(Set.of("선점 절","경쟁 절"),now.keySet());assertEquals(byHeading.get("선점 절"),now.get("선점 절"));
        assertEquals("confused",answer(now.get("선점 절")));
        // 주장마다 결과 한 행: 중복이 생기지 않는다.
        assertEquals(4,analogyRows());
        assertEquals(4,jdbc.queryForObject("select count(distinct claim_id) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
    }

    @Test void 근거가_바뀐_쌍은_다시_쓰고_글만_바뀐_답_대기_카드도_다시_쓰되_같은_카드다() throws Exception {
        UUID a=distinctCounterparts("개요","독점","상한");
        UUID first=submit(a);run(first);
        Map<String,UUID> before=byHeading(analogies(job(first)));
        UUID exclusive=counterpart("독점"),limit=counterpart("상한");
        editBody(exclusive,"B-독점",body(exclusive).replace("첫째 줄은 독점에 관한 시험 설명이다.","첫째 줄은 독점을 고쳐 쓴 시험 설명이다."));
        editBody(limit,"B-상한",body(limit)+"셋째 줄은 끝에 덧붙인 설명이다.\n");
        assertEquals(1,analogies(job(first)).size(),"근거를 잃은 카드는 보이지 않는다");
        drainIdle();
        server.paths.clear();
        UUID second=submit(a);run(second);
        assertEquals(2,count("/analogy/mappings"));
        assertEquals(List.of("completed","2"),run(second,"status","cards"));
        List<JsonNode> cards=analogies(job(second));
        assertEquals(before,byHeading(cards),"같은 문단 위치라 카드 id가 유지된다");
        for(JsonNode card:cards) {
            String bBody=body(UUID.fromString(card.path("evidenceB").path("noteId").asString()));
            assertSpan(bBody,card.path("evidenceB"));
            for(JsonNode mapping:card.path("analogy").path("mappings")) assertSpan(bBody,mapping.path("evidenceB"));
        }
        JsonNode rewritten=cards.stream().filter(c->c.path("id").asString().equals(before.get("독점 절").toString())).findFirst().orElseThrow();
        assertEquals(2,rewritten.path("revision").asInt(),"근거가 바뀌어 다시 쓴 카드는 revision이 오른다");
        assertEquals(2,jdbc.queryForObject("select count(distinct claim_id) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId));
    }

    @Test void 상대_노트가_가득_차면_대응을_쓰지_않고_답이_들어오면_빈자리를_다시_쓴다() throws Exception {
        UUID network=topic("네트워크"),os=topic("운영체제");
        UUID target=note("상대",os,AnalogyFlowIntegrationTest.body("개요","독점","상한","선점","경쟁"));
        var sources=new ArrayList<UUID>();
        for(String marker:List.of("독점","상한","선점","경쟁"))
            sources.add(note("원본 "+marker,network,AnalogyFlowIntegrationTest.body("개요",marker)));
        drainIdle();

        UUID firstCard=null;
        for(UUID source:sources.subList(0,3)) {
            UUID job=submit(source);run(job);
            JsonNode card=analogies(job(job)).getFirst();
            assertEquals(target.toString(),card.path("evidenceB").path("noteId").asString());
            if(firstCard==null) firstCard=UUID.fromString(card.path("id").asString());
        }
        server.paths.clear();
        UUID blocked=submit(sources.getLast());run(blocked);
        assertEquals(List.of("skipped","NO_CANDIDATES","0"),run(blocked,"status","reason","attempts"));
        assertEquals(0,count("/analogy/hypotheses"));
        assertEquals(0,count("/analogy/rankings"));
        assertEquals(0,count("/analogy/mappings"));
        assertEquals(0,count("/verifications/analogies"));
        assertTrue(analogies(job(blocked)).isEmpty());
        assertEquals(3,analogyRows());

        assertEquals(204,feedback(firstCard,"known"));
        UUID reopened=submit(sources.getLast());run(reopened);
        assertEquals(1,count("/analogy/mappings"));
        assertEquals(1,analogies(job(reopened)).size());
        assertEquals(4,analogyRows(),"기존에 답한 카드는 남는다");
    }

    @Test void 새_분석이_흐름을_건너뛰거나_실패해도_앞_분석의_답_대기_카드는_계속_보인다() throws Exception {
        UUID a=pair("A>B","독점","상한");
        UUID first=submit(a);run(first);
        Set<String> ids=ids(analogies(job(first)));assertEquals(1,ids.size());
        List<UUID> conclusions=jdbc.queryForList("select id from analysis_result where job_id=? and kind<>'analogy'",UUID.class,first);
        assertFalse(conclusions.isEmpty());
        // AI가 이 기능의 profile을 준비하지 않아 건너뜀
        server.analogyReady=false;
        UUID skipped=submit(a);run(skipped);
        assertEquals(List.of("skipped","AI_UNAVAILABLE"),run(skipped,"status","reason"));
        assertEquals(ids,ids(analogies(job(skipped))));
        // 새 결론 쪽의 기존 무효화는 그대로다: 앞 작업의 결과는 stale이 된다. 비슷한 개념 카드는 freshness와 상관없이 근거로 보인다.
        for(UUID id:conclusions) assertEquals("stale",jdbc.queryForObject("select freshness from analysis_result where id=?",String.class,id));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result where job_id=? and kind='analogy' and freshness='current'",Integer.class,first));
        server.analogyReady=true;
        // 기다리는 동안 이 사용자에게 기능이 꺼져 건너뜀(docs #69)
        UUID disabled=submit(a);assertTrue(worker.runOne());
        flag(false,"developers");assertTrue(analogyWorker.runOne());flag(true,"all");
        assertEquals(List.of("skipped","DISABLED"),run(disabled,"status","reason"));
        assertEquals(ids,ids(analogies(job(disabled))));
        // 다른 작업이 기다려도 양보하지 않는다(YIELDED가 생기지 않는다). 그 작업은 그대로 기다린다.
        UUID busy=submit(a);assertTrue(worker.runOne());
        UUID waiting=UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(Map.of("title","W","body","기다리는 노트")),otherBearer).andExpect(status().isCreated())).path("id").asString());
        UUID other=UUID.fromString(json(call("POST","/api/notes/"+waiting+"/analysis",null,otherBearer).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("completed","0"),run(busy,"status","cards"));
        assertEquals(ids,ids(analogies(job(busy))));
        assertEquals("pending",jdbc.queryForObject("select status from analysis_job where id=?",String.class,other));
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,other));
        // 흐름이 실패함(요청 노트를 고쳐 다시 나눠야 하는데 분할 요청이 503). 근거 문장은 그대로라 카드는 남는다.
        int version=jdbc.queryForObject("select version from note where id=?",Integer.class,a);
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body",body(a).replace("A>B","A>B 고침"),"version",version))).andExpect(status().isOk());
        server.analogy.failures.put("/analogy/paragraphs","503");
        UUID failed=submit(a);run(failed);
        assertEquals(List.of("failed","UNAVAILABLE"),run(failed,"status","reason"));
        assertEquals(ids,ids(analogies(job(failed))));
        assertEquals(1,analogies(json(call("GET","/api/recommendations",null))).size());
        for(String id:ids) assertEquals(204,feedback(UUID.fromString(id),"confused"),"그 카드에 답할 수 있다");
        assertFalse(configuration.quarantined());
    }

    @Test void 꺼진_계정의_응답은_흐름이_남긴_행이_없을_때와_글자_그대로_같다() throws Exception {
        UUID a=distinctCounterparts("A>B","독점","상한","선점"),b=counterpart("선점");
        UUID first=submit(a);run(first);
        List<JsonNode> cards=analogies(job(first));assertEquals(3,cards.size());
        assertEquals(204,feedback(UUID.fromString(cards.get(0).path("id").asString()),"understood"));
        assertEquals(204,feedback(UUID.fromString(cards.get(1).path("id").asString()),"known"));
        assertEquals(204,feedback(UUID.fromString(cards.get(2).path("id").asString()),"confused"));
        UUID conclusion=json(call("GET","/api/recommendations",null)).path("recommendations").valueStream()
                .filter(x->x.path("kind").asString().equals("conclusion")).map(x->UUID.fromString(x.path("id").asString())).findFirst().orElseThrow();
        assertEquals(204,feedback(conclusion,"understood"));
        UUID second=submit(b);run(second);
        assertEquals(3,analogyRows());
        UUID conclusionResult=jdbc.queryForObject("select id from analysis_result where claim_id=? and kind<>'analogy' order by created_at limit 1",UUID.class,conclusion);
        List<UUID> jobs=List.of(first,second);List<UUID> notes=List.of(a,b);
        // 켜진 계정은 비슷한 개념 카드를 본다(아래 비교가 헛돌지 않는다는 확인).
        Map<String,String> on=snapshot(jobs,notes,conclusionResult);

        Map<String,Map<String,String>> off=new LinkedHashMap<>();
        for(boolean enabled:new boolean[] {false,true}) { flag(enabled,"developers");off.put("enabled="+enabled,snapshot(jobs,notes,conclusionResult)); }
        // 같은 DB에서 이 기능이 남긴 행(카드·그 답·AI 단계 기록·실행 기록·색인·보관)을 모두 지운 상태가 기준이다.
        jdbc.update("delete from recommendation_feedback f using analysis_result r where r.id=f.result_id and r.kind='analogy'");
        jdbc.update("delete from analysis_result where kind='analogy'");
        jdbc.update("delete from analysis_stage where stage_key like 'analogy:%'");
        for(String table:new String[] {"analysis_analogy_run","analogy_memo","note_paragraph","note_paragraph_index"}) jdbc.update("delete from "+table);
        flag(false,"developers");
        Map<String,String> baseline=snapshot(jobs,notes,conclusionResult);
        // 기준도 새 코드가 만든다. 꺼진 계정의 응답에는 이 기능의 필드가 값이 null로라도 들어 있으면 안 된다.
        assertNoAnalogyFields(baseline);
        for(var entry:off.entrySet()) assertSameBodies(baseline,entry.getValue(),entry.getKey());
        assertNotEquals(baseline.get("list"),on.get("list"));assertNotEquals(baseline.get("job:"+first),on.get("job:"+first));assertNotEquals(baseline.get("graph"),on.get("graph"));
    }

    private static final List<String> OFF_KEYS=List.of("id","noteId","status","outcome","recommendations","createdAt","completedAt");
    private static final List<String> ON_KEYS=List.of("id","noteId","status","outcome","recommendations","analogyStatus","createdAt","completedAt");
    private String jobText(UUID job) throws Exception { return text(call("GET","/api/recommendation-jobs/"+job,null)); }
    /** 그 상태의 실행 행을 직접 넣는다(CHECK 제약이 요구하는 시각·이유·살아 있다는 표시를 채운다). */
    private void insertRun(UUID job,String status) {
        boolean open=status.equals("queued") || status.equals("running");
        jdbc.update("""
            insert into analysis_analogy_run(job_id,user_id,status,reason,started_at,finished_at,lease_token,lease_until)
            values (?,?,?,?,?,?,?,?)
            """,job,userId,status,status.equals("completed") || open?null:"INTERNAL",
                status.equals("queued")?null:java.sql.Timestamp.from(java.time.Instant.now()),open?null:java.sql.Timestamp.from(java.time.Instant.now()),
                status.equals("running")?UUID.randomUUID():null,status.equals("running")?java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(60)):null);
    }

    @Test void 켜진_계정은_완료_직후_pending이고_추천이_끝나면_completed이며_꺼진_계정의_응답에는_키가_없다() throws Exception {
        UUID a=pair("A>B","독점","상한");
        // 요청 경로: 작업이 아직 진행 중(pending)이면 키가 없다.
        JsonNode accepted=json(call("POST","/api/notes/"+a+"/recommendation-jobs",null).andExpect(status().isAccepted()));
        UUID job=UUID.fromString(accepted.path("id").asString());
        assertEquals("pending",accepted.path("status").asString());assertEquals(OFF_KEYS,fields(accepted));
        assertEquals(OFF_KEYS,fields(job(job)));
        assertTrue(worker.runOne());
        // 완료 직후: 일반 결과는 게시됐고 추천 실행은 대기 중이다.
        JsonNode queued=job(job);
        assertEquals("completed",queued.path("status").asString());assertEquals("pending",queued.path("analogyStatus").asString());assertEquals(ON_KEYS,fields(queued));
        assertTrue(analogies(queued).isEmpty());
        assertTrue(analogyWorker.runOne());
        JsonNode done=job(job);
        assertEquals("completed",done.path("analogyStatus").asString());assertEquals(ON_KEYS,fields(done));assertEquals(1,analogies(done).size());
        // MCP 도구는 켜져 있어도 이 필드를 주지 않는다.
        assertFalse(callTool("get_recommendations",Map.of("jobId",job.toString())).toString().contains("analogyStatus"));
        // 추천 실행 기록이 없는 작업에는 키가 없다(카드는 남아 있어도).
        jdbc.update("delete from analysis_analogy_run where job_id=?",job);
        assertEquals(OFF_KEYS,fields(job(job)));
        jdbc.update("insert into analysis_analogy_run(job_id,user_id,status,started_at,finished_at) values (?,?,'completed',clock_timestamp(),clock_timestamp())",job,userId);
        assertEquals(ON_KEYS,fields(job(job)));
        // 기록이 있는데 이 사용자에게 꺼지면 키가 없고, 기록이 없을 때와 글자 그대로 같다. 다시 켜면 돌아온다.
        flag(false,"developers");
        String off=jobText(job);
        assertEquals(OFF_KEYS,fields(job(job)));assertFalse(off.contains("analogyStatus"));
        jdbc.update("delete from analysis_analogy_run where job_id=?",job);
        assertEquals(off,jobText(job));
        jdbc.update("insert into analysis_analogy_run(job_id,user_id,status,started_at,finished_at) values (?,?,'completed',clock_timestamp(),clock_timestamp())",job,userId);
        assertEquals(off,jobText(job));
        flag(true,"all");
        assertEquals("completed",job(job).path("analogyStatus").asString());
        jdbc.update("update analysis_analogy_run set status='queued',started_at=null,finished_at=null where job_id=?",job);
        flag(false,"developers");
        assertFalse(jobText(job).contains("analogyStatus"),"대기 중인 기록도 꺼진 계정에는 보이지 않는다");
    }

    @Test void 추천_실행의_여섯_상태는_pending과_completed로_옮겨지고_실행_기록이_없으면_키가_없다() throws Exception {
        UUID a=pair("A>B","독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        String[][] states={{"queued","pending"},{"running","pending"},{"completed","completed"},{"partial","completed"},{"skipped","completed"},{"failed","completed"}};
        for(String[] state:states) {
            jdbc.update("delete from analysis_analogy_run where job_id=?",job);
            insertRun(job,state[0]);
            assertEquals(state[1],job(job).path("analogyStatus").asString(),state[0]);
        }
        jdbc.update("delete from analysis_analogy_run where job_id=?",job);
        assertEquals(OFF_KEYS,fields(job(job)));
    }

    @Test void 추천이_건너뛰어지거나_실패하거나_버려져도_completed다() throws Exception {
        UUID a=pair("A>B","독점","상한");
        UUID first=submit(a);run(first);
        assertEquals("completed",job(first).path("analogyStatus").asString());
        // AI가 이 기능의 profile을 준비하지 않아 건너뜀
        server.analogyReady=false;
        UUID skipped=submit(a);assertTrue(worker.runOne());
        assertEquals("pending",job(skipped).path("analogyStatus").asString());
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("skipped","AI_UNAVAILABLE"),run(skipped,"status","reason"));
        assertEquals("completed",job(skipped).path("analogyStatus").asString());
        server.analogyReady=true;
        // 흐름이 실패함(요청 노트를 고쳐 다시 나눠야 하는데 분할 요청이 503)
        int version=jdbc.queryForObject("select version from note where id=?",Integer.class,a);
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body",body(a).replace("A>B","A>B 고침"),"version",version))).andExpect(status().isOk());
        server.analogy.failures.put("/analogy/paragraphs","503");
        UUID failed=submit(a);assertTrue(worker.runOne());
        assertEquals("pending",job(failed).path("analogyStatus").asString());
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("failed","UNAVAILABLE"),run(failed,"status","reason"));
        assertEquals("completed",job(failed).path("analogyStatus").asString());
        server.analogy.failures.clear();
        // 기다리는 동안 기능이 꺼져 건너뜀
        UUID disabled=submit(a);assertTrue(worker.runOne());
        flag(false,"developers");assertTrue(analogyWorker.runOne());flag(true,"all");
        assertEquals(List.of("skipped","DISABLED"),run(disabled,"status","reason"));
        assertEquals("completed",job(disabled).path("analogyStatus").asString());
        // 더 새 분석이 먼저 완료돼 대기 중인 실행이 닫힘: 예전 작업은 자기 실행(SUPERSEDED)을 따라 completed, 새 작업은 대기라 pending
        UUID older=submit(a);assertTrue(worker.runOne());
        assertEquals("pending",job(older).path("analogyStatus").asString());
        UUID newer=submit(a);assertTrue(worker.runOne());
        assertEquals(List.of("skipped","SUPERSEDED"),run(older,"status","reason"));
        assertEquals("completed",job(older).path("analogyStatus").asString(),"예전 작업 id는 그 작업 자신의 실행을 따른다");
        assertEquals("pending",job(newer).path("analogyStatus").asString());
        assertTrue(analogyWorker.runOne());
        assertEquals("completed",job(newer).path("analogyStatus").asString());
        assertEquals("completed",job(older).path("analogyStatus").asString());
        assertEquals("completed",job(first).path("analogyStatus").asString(),"더 새 작업이 있어도 예전 작업의 값은 그대로다");
    }

    @Test void 작업이_진행_중이거나_실패_취소_대체로_끝났으면_실행_기록이_있어도_키가_없다() throws Exception {
        UUID a=pair("A>B","독점","상한");
        UUID waiting=submit(a);
        insertRun(waiting,"queued");
        assertEquals("pending",job(waiting).path("status").asString());assertEquals(OFF_KEYS,fields(job(waiting)));
        jdbc.update("delete from analysis_analogy_run where job_id=?",waiting);
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where id=?",waiting);
        insertRun(waiting,"completed");
        JsonNode cancelled=job(waiting);
        assertEquals("RECOMMENDATION_FAILED",cancelled.path("outcome").asString());assertEquals(OFF_KEYS,fields(cancelled));

        UUID b=note("F-"+UUID.randomUUID(),topic("T-"+UUID.randomUUID()),AnalogyFlowIntegrationTest.body("F>G","독점","상한"));
        drainIdle();
        work.submit(userId,b);Work claimed=work.claim();assertEquals(b,claimed.noteId());
        work.fail(claimed,"INVALID_RESPONSE");
        insertRun(claimed.id(),"completed");
        JsonNode failed=job(claimed.id());
        assertEquals("RECOMMENDATION_FAILED",failed.path("outcome").asString());assertEquals(OFF_KEYS,fields(failed));
    }

    @Test void 대체된_작업의_조회는_이어_실행_작업의_값을_따른다() throws Exception {
        UUID a=pair("A>B","독점","상한"),b=other();
        work.submit(userId,a);Work first=work.claim();assertEquals(a,first.noteId());
        int version=jdbc.queryForObject("select version from note where id=?",Integer.class,b);
        call("PUT","/api/notes/"+b,mapper.writeValueAsString(Map.of("title","B","body",body(b)+"덧붙인 줄이다.\n","version",version))).andExpect(status().isOk());
        assertEquals("superseded",jdbc.queryForObject("select lifecycle_state from analysis_job where id=?",String.class,first.id()));
        // 이어 실행을 기다리는 동안: 작업이 pending이라 키가 없다.
        JsonNode waiting=job(first.id());assertEquals("pending",waiting.path("status").asString());assertEquals(OFF_KEYS,fields(waiting));
        assertTrue(work.resume(null));Work resumed=work.claim();assertNotEquals(first.id(),resumed.id());
        assertEquals(OFF_KEYS,fields(job(first.id())),"이어 실행이 돌고 있다");
        work.complete(resumed,new PipelineOutput(List.of(),List.of(),List.of()));
        // 이어 실행이 완료되고 추천 실행이 대기 중이면, 처음 요청한 id로 조회해도 pending이다.
        JsonNode followed=job(first.id());
        assertEquals(first.id().toString(),followed.path("id").asString());assertEquals("completed",followed.path("status").asString());
        assertEquals("pending",followed.path("analogyStatus").asString());assertEquals(job(resumed.id()).path("analogyStatus"),followed.path("analogyStatus"));
        // 대체된 작업 자신의 실행은 없으므로 이어 실행 작업의 것만 값이 된다.
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_analogy_run where job_id=?",Integer.class,first.id()));
        assertTrue(analogyWorker.runOne());
        assertEquals("completed",job(first.id()).path("analogyStatus").asString());assertEquals("completed",job(resumed.id()).path("analogyStatus").asString());
        // 꺼진 계정은 같은 조회에서 키가 없다.
        flag(false,"developers");
        assertEquals(OFF_KEYS,fields(job(first.id())));
        flag(true,"all");
        // 이어 실행 없이 대체로 끝난 작업(연속 대체 상한 등)은 키가 없다.
        work.submit(userId,a);Work third=work.claim();
        version=jdbc.queryForObject("select version from note where id=?",Integer.class,b);
        call("PUT","/api/notes/"+b,mapper.writeValueAsString(Map.of("title","B","body",body(b)+"한 줄 더.\n","version",version))).andExpect(status().isOk());
        jdbc.update("update note set analysis_rerequested=false where id=?",a);
        insertRun(third.id(),"completed");
        JsonNode ended=job(third.id());
        assertEquals("completed",ended.path("status").asString());assertEquals("NO_RECOMMENDATIONS",ended.path("outcome").asString());assertEquals(OFF_KEYS,fields(ended));
    }

    @Test void 지난_카드의_발상_채우기는_분석에_양보하고_실패한_임베딩을_다시_시도한다() throws Exception {
        UUID a = pair("독점","상한");
        UUID job = submit(a);
        run(job);
        List<UUID> results = jdbc.queryForList("select id from analysis_result where job_id=? and kind='analogy'",UUID.class,job);
        assertEquals(1,results.size());
        UUID result = results.getFirst();
        // 앞 테스트가 남긴 카드는 재시도 대기로 두어 이번 카드가 선점된다.
        jdbc.update("""
            insert into analysis_analogy_idea_embedding(result_id,profile,dimensions,retry_at)
            select result_id,'embeddings-bge-m3-1',1024,clock_timestamp()+interval '1 hour'
            from analysis_analogy where result_id<>?
            on conflict (result_id,profile,dimensions) do update set retry_at=excluded.retry_at
            """,result);

        UUID blocker = submit(note("분석 중인 노트",null,"분석이 먼저 진행된다."));
        Work running = work.claim();
        assertEquals(blocker,running.id());
        server.requests.clear();
        server.paths.clear();
        assertFalse(index.runIdle());
        assertEquals(0,count("/embeddings"));
        assertEquals(0,ideaEmbeddingRows(result,false));
        work.fail(running,"INTERNAL");

        var reservationCommitted = new java.util.concurrent.atomic.AtomicBoolean();
        server.analogy.onCall = (path, call) -> {
            if (path.equals("/embeddings")) reservationCommitted.set(ideaEmbeddingRows(result,false)==1);
        };
        server.analogy.failures.put("/embeddings","422");
        assertTrue(index.runIdle());
        assertEquals(1,count("/embeddings"));
        assertTrue(reservationCommitted.get(),"HTTP 요청 전에 선점이 다른 연결에서 보여야 한다");
        assertEquals(1,ideaEmbeddingRows(result,false));
        JsonNode first = server.requests.getFirst();
        assertEquals(result.toString(),first.path("items").get(0).path("itemId").asString());
        assertEquals(jdbc.queryForObject("select conclusion from analysis_result where id=?",String.class,result),
                first.path("items").get(0).path("text").asString());

        server.analogy.failures.clear();
        jdbc.update("update analysis_analogy_idea_embedding set retry_at=clock_timestamp() where result_id=?",result);
        assertTrue(index.runIdle());
        assertEquals(2,count("/embeddings"));
        assertEquals(first,server.requests.getLast(),"같은 자료의 재시도는 같은 입력과 멱등 키를 쓴다");
        assertEquals(1,ideaEmbeddingRows(result,true));
        assertFalse(configuration.quarantined());
    }

    private int ideaEmbeddingRows(UUID result, boolean filled) {
        return jdbc.queryForObject("""
            select count(*) from analysis_analogy_idea_embedding
            where result_id=? and (embedding is not null)=?
            """,Integer.class,result,filled);
    }

    // ---- 보조

    private void flag(boolean enabled,String audience) { jdbc.update("update feature_flag set enabled=?,audience=? where key='analogy'",enabled,audience); }
    private UUID submit(UUID note) throws Exception { return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString()); }
    /** 분석 worker로 작업을 완료하고(일반 결과 게시), 추천 worker로 대기 중인 추천 실행을 모두 돌린다. */
    private void run(UUID job) {
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job),
                ()->jdbc.queryForObject("select coalesce(failure_code,lifecycle_state) from analysis_job where id=?",String.class,job));
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
    }
    private void drainIdle() { for(int i=0;i<100 && worker.runOne();i++) { } }
    private long count(String path) { return server.paths.stream().filter(path::equals).count(); }
    private String body(UUID note) { return jdbc.queryForObject("select body from note where id=?",String.class,note); }
    private int analogyRows() { return jdbc.queryForObject("select count(*) from analysis_result where kind='analogy' and user_id=?",Integer.class,userId); }
    private List<String> run(UUID job,String... columns) {
        var row=jdbc.queryForMap("select * from analysis_analogy_run where job_id=?",job);
        var out=new ArrayList<String>();for(String column:columns) out.add(String.valueOf(row.get(column)));return out;
    }
    private JsonNode job(UUID job) throws Exception { return json(call("GET","/api/recommendation-jobs/"+job,null).andExpect(status().isOk())); }
    private static List<JsonNode> analogies(JsonNode view) {
        return view.path("recommendations").valueStream().filter(c->c.path("kind").asString().equals("analogy")).toList();
    }
    private static Set<String> ids(List<JsonNode> cards) { var out=new HashSet<String>();cards.forEach(c->out.add(c.path("id").asString()));return out; }
    /** 카드마다 A쪽 문단의 가장 안쪽 제목 → 카드 id. */
    private static Map<String,UUID> byHeading(List<JsonNode> cards) {
        var out=new LinkedHashMap<String,UUID>();
        for(JsonNode card:cards) { JsonNode path=card.path("analogy").path("headingPathA");out.put(path.get(path.size()-1).asString(),UUID.fromString(card.path("id").asString())); }
        return out;
    }
    private String answer(UUID id) throws Exception {
        return json(call("GET","/api/recommendations",null)).path("recommendations").valueStream().filter(x->x.path("id").asString().equals(id.toString())).findFirst().orElseThrow().path("status").asString();
    }
    private int feedback(UUID id,String action) throws Exception {
        return call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\""+action+"\"}").andReturn().getResponse().getStatus();
    }
    private static void assertSpan(String body,JsonNode evidence) {
        assertEquals(evidence.path("quote").asString(),body.substring(evidence.path("startOffset").asInt(),evidence.path("endOffset").asInt()),evidence.toString());
    }
    private static List<String> fields(JsonNode node) { var out=new ArrayList<String>();node.propertyNames().forEach(out::add);return out; }
    /** 두 주제에 같은 표지 단어의 절을 가진 노트 A·B를 만들고 색인을 채운 뒤 A를 준다. B는 {@link #other()}로 받는다. */
    private UUID pair(String head,String... markers) throws Exception {
        boolean linked=head.contains(">");String[] all=linked?markers:prepend(head,markers);
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body(linked?head:"개요",all));
        lastOther=note("B",topic("운영체제"),AnalogyFlowIntegrationTest.body(linked?"B>C":"개요",all));
        drainIdle();server.paths.clear();server.requests.clear();
        return a;
    }
    private UUID distinctCounterparts(String head,String... markers) throws Exception {
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body(head,markers)),os=topic("운영체제");
        for(String marker:markers) note("B-"+marker,os,AnalogyFlowIntegrationTest.body("B>C",marker));
        drainIdle();server.paths.clear();server.requests.clear();
        return a;
    }
    private UUID counterpart(String marker) {
        return jdbc.queryForObject("select id from note where user_id=? and title=?",UUID.class,userId,"B-"+marker);
    }
    private void editBody(UUID id,String title,String body) throws Exception {
        int version=jdbc.queryForObject("select version from note where id=?",Integer.class,id);
        call("PUT","/api/notes/"+id,mapper.writeValueAsString(Map.of("title",title,"body",body,"version",version))).andExpect(status().isOk());
    }
    private UUID lastOther;
    private UUID other() { return lastOther; }
    private static String[] prepend(String first,String[] rest) { var out=new String[rest.length+1];out[0]=first;System.arraycopy(rest,0,out,1,rest.length);return out; }

    private Map<String,String> snapshot(List<UUID> jobs,List<UUID> notes,UUID conclusionResult) throws Exception {
        var out=new LinkedHashMap<String,String>();
        for(UUID job:jobs) {
            out.put("job:"+job,text(call("GET","/api/recommendation-jobs/"+job,null)));
            out.put("mcpJob:"+job,callTool("get_recommendations",Map.of("jobId",job.toString())).toString());
        }
        for(UUID note:notes) out.put("latest:"+note,text(call("GET","/api/notes/"+note+"/recommendation-jobs/latest",null)));
        out.put("list",text(call("GET","/api/recommendations",null)));
        out.put("graph",text(call("GET","/api/graph/bridges",null)));
        out.put("history",text(call("GET","/api/candidates?view=history&limit=20",null)));
        out.put("candidates",text(call("GET","/api/candidates",null)));
        out.put("candidate",text(call("GET","/api/candidates/"+conclusionResult,null)));
        out.put("reviews",text(call("GET","/api/reviews",null)));
        out.put("features",text(call("GET","/api/features",null)));
        return out;
    }
    private String text(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        var response=result.andReturn().getResponse();
        return response.getStatus()+" "+response.getContentAsString(StandardCharsets.UTF_8);
    }
    private static void assertNoAnalogyFields(Map<String,String> bodies) {
        for(var entry:bodies.entrySet()) for(String field:List.of("\"kind\"","\"analogy\"","\"analogyEnabled\"","\"analogyStatus\""))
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
}
