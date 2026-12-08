package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.worker.AnalogyWorker;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 비슷한 개념 추천 흐름의 시간 한도. 호출 하나의 제한을 2초로 줄여 호출 시간 초과를 짧게 확인하고, 흐름 마감(flowLimit)은 5초로 줄인다.
 * 흐름 마감은 추천 worker가 돌리기 시작할 때부터 세고(분석 작업의 마감과 무관하다, docs #69), 임베딩 차례를 기다린 시간과 임베딩 요청이 걸린 시간만큼 늦춘다(docs #85,
 * 그 시험은 AnalogyFlowEmbeddingTimeIntegrationTest).
 * 호출 시간 초과를 보는 시험의 앞 단계는 합성 응답이라 흐름 마감에 닿지 않고, 느린 응답(0.8초)은 호출 제한보다 충분히 짧게 둔다.
 * 어느 경우에도 작업은 이미 성공해 기존 결과가 게시돼 있고 AI 격리가 일어나지 않는다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.analogy.readiness-cache=0s",
        "capstone.ai.client.call-timeout=2s","capstone.ai.client.embedding-timeout=2s","capstone.ai.client.max-attempts=1",
        "capstone.ai.analogy.flow-limit=5s"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalogyFlowDeadlineIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { Path path=Files.createTempFile("synthetic-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorker worker;
    @Autowired AnalogyWorker analogyWorker;
    @Autowired AnalysisWorkService work;
    @Autowired AiPipelineConfiguration configuration;
    @MockitoBean AnalogyResultRepository analogyResults;

    @BeforeEach void reset() {
        AnalogyFlowIntegrationTest.stubCardAvailability(analogyResults);
        server.mode="normal";server.requests.clear();server.paths.clear();server.analogy.reset();server.analogyReady=true;
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
        jdbc.update("delete from analysis_analogy_run where status in ('queued','running')");
        jdbc.update("""
            insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status)
            select n.id,n.user_id,n.version,encode(sha256(convert_to(n.body,'UTF8')),'hex'),'analogy-segment-1','embeddings-bge-m3-1','ready' from note n
            on conflict(note_id) do update set note_version=excluded.note_version,body_sha256=excluded.body_sha256,status='ready',attempts=0
            """);
        jdbc.update("update feature_flag set enabled=true,audience='all' where key='analogy'");
    }

    @ParameterizedTest
    @ValueSource(strings={"/analogy/paragraphs","/analogy/hypotheses","/analogy/rankings","/analogy/mappings","/verifications/analogies","/embeddings"})
    void aSlowCallTimesOutWithoutFailingTheJob(String path) throws Exception {
        note("B",topic("운영체제"),AnalogyFlowIntegrationTest.body("B>C","독점","상한"));drain();
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("A>B","독점","상한"));
        server.analogy.failures.put(path,"sleep:3000");
        UUID job=submit(a);run(job);
        assertTrue(server.paths.contains(path));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where job_id=? and kind='graph'",Integer.class,job));
        assertFalse(configuration.quarantined());
        verify(analogyResults,never()).publish(any(),any());
        assertEquals("failed",jdbc.queryForObject("select status from analysis_analogy_run where job_id=?",String.class,job));
        // 호출 하나의 시간 초과는 AiHttpClient에서 어느 시계가 먼저 걸리느냐에 따라 TIMEOUT 또는 UNAVAILABLE이다(흐름 시간은 넉넉히 남아 있으므로 오류다).
        assertTrue(List.of("TIMEOUT","UNAVAILABLE").contains(jdbc.queryForObject("select reason from analysis_analogy_run where job_id=?",String.class,job)));
    }

    @Test void flowStopsAtItsOwnDeadlineAndKeepsTheCardsVerifiedSoFar() throws Exception {
        UUID os=topic("운영체제");
        for(String marker:List.of("독점","상한","선점","경쟁"))
            note("B-"+marker,os,AnalogyFlowIntegrationTest.body("개요",marker));
        drain();
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("개요","독점","상한","선점","경쟁"));drain();
        // LLM 단계는 호출마다 1초(호출 제한 2초보다 짧다). 임베딩 시간은 흐름 마감에서 빠지므로 임베딩은 늦추지 않고 LLM 단계만 늦춘다.
        // 첫 후보만 일찍 끝나고 한 묶음의 나머지 후보는 검사가 오래 걸려 흐름 마감(돌기 시작한 뒤 5초)을 넘긴다.
        for(String path:List.of("/analogy/hypotheses","/analogy/rankings","/analogy/mappings","/verifications/analogies")) server.analogy.failures.put(path,"sleep:1000");
        server.analogy.failureFor=(path,request)->path.equals("/verifications/analogies") && !request.path("a").path("quote").asString().contains("독점")?"sleep:3000":null;
        UUID job=submit(a);run(job);
        var row=jdbc.queryForMap("select status,reason,cards,(extract(epoch from finished_at-started_at)*1000)::bigint-5000 late from analysis_analogy_run where job_id=?",job);
        assertEquals("partial",row.get("status"),row.toString());assertEquals("TIMEOUT",row.get("reason"));
        assertTrue(((Number)row.get("late")).longValue()<2_000,"흐름 마감에서 곧 멈춘다: "+row);
        assertTrue(((Number)row.get("cards")).intValue()<4,row.toString());
        if(((Number)row.get("cards")).intValue()>0) verify(analogyResults).publish(any(),any());
        assertFalse(configuration.quarantined());
    }

    @Test void whileAGeneralAnalysisRunsTheFlowSendsNoNewEmbeddingAndTheWaitIsNotCountedInItsDeadline() throws Exception {
        note("B",topic("운영체제"),AnalogyFlowIntegrationTest.body("개요","독점","상한"));drain();
        // A는 나뉘었지만 임베딩되지 않아(실행 앞 색인이 상한까지 실패한 노트) 흐름이 문단 임베딩부터 보내야 한다.
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("개요","독점","상한"));
        UUID job=submit(a);run(job,false);
        server.analogy.failureFor=(path,request)->path.equals("/embeddings")?"garbage":null;
        for(int i=0;i<3;i++) assertTrue(analogyWorker.runOne());
        server.analogy.failureFor=null;
        assertEquals(3,jdbc.queryForObject("select attempts from note_paragraph_index where note_id=?",Integer.class,a));
        // 다른 노트의 일반 분석이 도는 중이다(선점해 살아 있다는 표시를 가진 채 둔다).
        // 다른 계정의 분석이다(이 계정의 분석이 끝나지 않았으면 추천 실행을 선점하지 않는다).
        UUID other=UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(java.util.Map.of("title","C","body","다른 노트")),otherBearer).andExpect(status().isCreated())).path("id").asString());
        UUID running=UUID.fromString(json(call("POST","/api/notes/"+other+"/analysis",null,otherBearer).andExpect(status().isAccepted())).path("id").asString());
        var held=work.claim();assertEquals(running,held.id());
        server.paths.clear();server.requests.clear();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            // LLM 단계(가상 대응)는 그동안에도 나간다.
            for(long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);count("/analogy/hypotheses")==0 && System.nanoTime()-until<0;) Thread.sleep(50);
            assertEquals(1,count("/analogy/hypotheses"),server.paths.toString());
            // 흐름 마감(5초)을 넘도록 일반 분석이 계속 돌게 둔다. 그동안 추천의 임베딩은 하나도 나가지 않는다.
            var started=jdbc.queryForObject("select started_at from analysis_analogy_run where job_id=?",java.sql.Timestamp.class,job).toInstant();
            while(Instant.now().isBefore(started.plusMillis(6_000))) Thread.sleep(100);
            assertEquals(0,embeddings(),server.paths.toString());
            assertEquals("running",jdbc.queryForObject("select status from analysis_analogy_run where job_id=?",String.class,job));
            work.fail(held,"CANCELLED");
            assertTrue(future.get(30,TimeUnit.SECONDS));
        }
        var row=jdbc.queryForMap("select status,reason,cards,(extract(epoch from finished_at-started_at)*1000)::bigint duration from analysis_analogy_run where job_id=?",job);
        assertEquals("completed",row.get("status"),"기다린 시간은 흐름의 5초에 들지 않는다: "+row);assertEquals(1,((Number)row.get("cards")).intValue());
        assertTrue(((Number)row.get("duration")).longValue()>6_000,"durationMs에는 임베딩 차례를 기다린 시간이 들어간다: "+row);
        assertEquals(1,server.analogy.peak.get("/embeddings"));
    }

    @Test void aFlowThatRunsOutOfTimeWithoutCardsIsQueuedAgainOnceAndClosedTheSecondTime() throws Exception {
        note("B",topic("운영체제"),AnalogyFlowIntegrationTest.body("개요","독점"));
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("개요","독점"));drain();
        // 앞 단계가 3.5초를 쓰고 검사는 응답하지 않는다. 검사는 호출 제한(2초)보다 남은 흐름 시간이 짧을 때 나가 흐름 마감(5초)에 끊긴다(partial·TIMEOUT, 카드 없음).
        server.analogy.failures.put("/analogy/hypotheses","sleep:1500");server.analogy.failures.put("/analogy/rankings","sleep:1500");
        server.analogy.failures.put("/analogy/mappings","sleep:500");server.analogy.failures.put("/verifications/analogies","sleep:10000");
        UUID job=submit(a);run(job,false);
        int general=jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key not like 'analogy:%'",Integer.class,job);
        var queued=jdbc.queryForObject("select queued_at from analysis_analogy_run where job_id=?",java.sql.Timestamp.class,job).toInstant();
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("queued","null","0","0","0","1"),row(job,"status","reason","queries","attempts","requeues","timeout_retries"),"한 번 대기로 되돌린다");
        assertTrue(jdbc.queryForObject("select queued_at from analysis_analogy_run where job_id=?",java.sql.Timestamp.class,job).toInstant().isAfter(queued));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:%'",Integer.class,job));
        assertEquals(general,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key not like 'analogy:%'",Integer.class,job));
        verify(analogyResults,never()).publish(any(),any());
        // 다시 도는 회차도 보관한 결과 없이 같은 단계를 다시 부르게 하면 다시 시간이 다 된다. 단계 기록을 지웠으므로 같은 단계의 요청이 예전 기록과 부딪히지 않는다.
        jdbc.update("delete from analogy_memo where user_id=?",userId);
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("partial","TIMEOUT","0","1"),row(job,"status","reason","cards","timeout_retries"),"두 번째 시간 초과는 닫는다");
        assertFalse(analogyWorker.runOne());
        assertFalse(configuration.quarantined());
    }

    private List<String> row(UUID job,String... columns) {
        var row=jdbc.queryForMap("select * from analysis_analogy_run where job_id=?",job);
        var out=new java.util.ArrayList<String>();for(String column:columns) out.add(String.valueOf(row.get(column)));return out;
    }
    private long count(String path) { return server.paths.stream().filter(path::equals).count(); }
    /** 추천용 임베딩 요청 수(기존 그래프 흐름의 한 글자 개념 이름 임베딩은 세지 않는다). */
    private long embeddings() { return server.requests.stream().filter(r->r.has("expectedDimensions") && r.path("items").valueStream().anyMatch(i->i.path("text").asString().length()>1)).count(); }
    private UUID submit(UUID note) throws Exception { return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString()); }
    private void run(UUID job) { run(job,true); }
    /** 분석 worker로 작업을 완료하고, analogy면 추천 worker로 그 추천 실행을 돌린다(실행 앞 색인과 시간 초과 뒤 다시 도는 것까지). */
    private void run(UUID job,boolean analogy) {
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
        if(analogy) { assertTrue(analogyWorker.runOne());for(int i=0;i<10 && analogyWorker.runOne();i++) { } }
    }
    private void drain() { for(int i=0;i<100 && worker.runOne();i++) { } }
}
