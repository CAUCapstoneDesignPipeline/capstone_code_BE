package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 비슷한 개념 추천 흐름의 시간 한도. 호출 하나의 제한을 2초로 줄여 호출 시간 초과를 짧게 확인하고, 흐름 마감은 작업 마감을 당겨
 * (흐름 마감 = 작업 마감 60초 전) 몇 초 뒤로 둔다. 흐름 한도(30초)는 호출 시간 초과를 보는 시험에서 느린 환경에서도 흐름 마감에
 * 닿지 않게 넉넉히 두고, 느린 응답(0.8초)은 호출 제한보다 충분히 짧게 둔다. 어느 경우에도 작업은 성공하고 기존 결과가 게시되며 AI 격리가 일어나지 않는다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.analogy.readiness-cache=0s",
        "capstone.ai.client.call-timeout=2s","capstone.ai.client.embedding-timeout=2s","capstone.ai.client.max-attempts=1",
        "capstone.ai.analogy.flow-limit=30s","capstone.ai.analogy.minimum-time=1s"})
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
    @Autowired AiPipelineConfiguration configuration;
    @MockitoBean AnalogyResultRepository analogyResults;

    @BeforeEach void reset() {
        server.mode="normal";server.requests.clear();server.paths.clear();server.analogy.reset();server.analogyReady=true;
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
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
        note("B",topic("운영체제"),AnalogyFlowIntegrationTest.body("개요","독점","상한","선점","경쟁"));drain();
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("개요","독점","상한","선점","경쟁"));drain();
        // 호출마다 0.8초(호출 제한 2초보다 넉넉히 짧다). 첫 후보만 일찍 끝나고 한 묶음의 나머지 후보는 검사가 오래 걸려 흐름 마감을 넘긴다.
        for(String path:List.of("/analogy/hypotheses","/embeddings","/analogy/rankings","/analogy/mappings","/verifications/analogies")) server.analogy.failures.put(path,"sleep:800");
        server.analogy.failureFor=(path,request)->path.equals("/verifications/analogies") && !request.path("a").path("quote").asString().contains("독점")?"sleep:3000":null;
        UUID job=submit(a);
        // 흐름 마감(작업 마감 60초 전)을 지금부터 5초 뒤로 당긴다.
        jdbc.update("update analysis_job set deadline=clock_timestamp()+interval '65 seconds' where id=?",job);
        run(job);
        var row=jdbc.queryForMap("""
            select r.status,r.reason,r.cards,(extract(epoch from r.finished_at-(j.deadline-interval '60 seconds'))*1000)::bigint late
            from analysis_analogy_run r join analysis_job j on j.id=r.job_id where r.job_id=?
            """,job);
        assertEquals("partial",row.get("status"),row.toString());assertEquals("TIMEOUT",row.get("reason"));
        assertTrue(((Number)row.get("late")).longValue()<2_000,"흐름 마감에서 곧 멈춘다: "+row);
        assertTrue(((Number)row.get("cards")).intValue()<4,row.toString());
        if(((Number)row.get("cards")).intValue()>0) verify(analogyResults).publish(any(),any());
        assertFalse(configuration.quarantined());
    }

    private UUID submit(UUID note) throws Exception { return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString()); }
    private void run(UUID job) {
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
    }
    private void drain() { for(int i=0;i<100 && worker.runOne();i++) { } }
}
