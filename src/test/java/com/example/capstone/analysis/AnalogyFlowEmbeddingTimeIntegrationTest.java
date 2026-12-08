package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalogyWorker;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 비슷한 개념 추천 흐름의 마감에서 임베딩 시간을 빼는 규칙과 실행 전체 상한(docs #85). 흐름 마감(flowLimit)은 3초, 실행 상한(runLimit)은 10초로 줄이고
 * 임베딩 시간 제한은 넉넉히 둬(40초, 허용 상한) 임베딩 하나가 두 한도보다 오래 걸릴 수 있게 한다. LLM 단계가 flowLimit을 넘기는 경우는 AnalogyFlowDeadlineIntegrationTest가 본다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.analogy.readiness-cache=0s",
        "capstone.ai.client.call-timeout=5s","capstone.ai.client.embedding-timeout=40s","capstone.ai.client.max-attempts=1",
        "capstone.ai.analogy.flow-limit=3s","capstone.ai.analogy.run-limit=10s"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalogyFlowEmbeddingTimeIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { Path path=Files.createTempFile("synthetic-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorker worker;
    @Autowired AnalogyWorker analogyWorker;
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

    @Test void anEmbeddingSlowerThanTheFlowLimitDoesNotTimeTheFlowOutAndTheLlmStagesGoOn() throws Exception {
        note("B",topic("운영체제"),AnalogyFlowIntegrationTest.body("개요","독점","상한"));
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("개요","독점","상한"));drain();
        // 추천용 임베딩 하나가 4.5초(흐름 마감 3초보다 길다). LLM 단계는 모두 0.2초라 흐름 마감 안이다.
        for(String path:List.of("/analogy/hypotheses","/analogy/rankings","/analogy/mappings","/verifications/analogies")) server.analogy.failures.put(path,"sleep:200");
        server.analogy.failureFor=(path,request)->path.equals("/embeddings")?"sleep:4500":null;
        UUID job=submit(a);
        long from=System.nanoTime();
        run(job);
        long took=(System.nanoTime()-from)/1_000_000;
        var row=jdbc.queryForMap("select status,reason,cards,timeout_retries,(extract(epoch from finished_at-started_at)*1000)::bigint duration from analysis_analogy_run where job_id=?",job);
        assertEquals("completed",row.get("status"),row.toString());
        assertEquals(1,((Number)row.get("cards")).intValue(),row.toString());
        assertEquals(0,((Number)row.get("timeout_retries")).intValue());
        assertTrue(((Number)row.get("duration")).longValue()>3_000,"임베딩이 흐름 마감(3초)보다 오래 걸렸다: "+row+" took="+took);
        assertTrue(count("/analogy/rankings")>0 && count("/analogy/mappings")>0 && count("/verifications/analogies")>0,server.paths.toString());
        verify(analogyResults).publish(any(),any());
        assertFalse(configuration.quarantined());
    }

    @Test void anEmbeddingThatPassesTheRunLimitClosesAsTimeoutAndWithoutCardsGoesBackToQueueOnce() throws Exception {
        note("B",topic("운영체제"),AnalogyFlowIntegrationTest.body("개요","독점","상한"));
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("개요","독점","상한"));drain();
        // 임베딩이 끝나지 않는다. 흐름 마감은 그동안 계속 늦춰지므로 실행 상한(10초)만이 이 실행을 끝낼 수 있다.
        server.analogy.failureFor=(path,request)->path.equals("/embeddings")?"sleep:30000":null;
        UUID job=submit(a);run(job,false);
        long from=System.nanoTime();
        assertTrue(analogyWorker.runOne());
        long took=(System.nanoTime()-from)/1_000_000;
        assertTrue(took>=9_000 && took<20_000,"실행 상한(10초)에서 끝난다: "+took);
        assertEquals(List.of("queued","null","0","1"),row(job,"status","reason","cards","timeout_retries"),"카드가 없으니 한 번 대기로 되돌린다");
        verify(analogyResults,never()).publish(any(),any());
        // 다시 도는 회차는 상한을 새로 센다. 이번에는 임베딩이 바로 끝나 흐름이 마무리된다.
        server.analogy.failureFor=null;
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("completed","null","1","1"),row(job,"status","reason","cards","timeout_retries"));
        assertFalse(configuration.quarantined());
    }

    private List<String> row(UUID job,String... columns) {
        var row=jdbc.queryForMap("select * from analysis_analogy_run where job_id=?",job);
        var out=new java.util.ArrayList<String>();for(String column:columns) out.add(String.valueOf(row.get(column)));return out;
    }
    private long count(String path) { return server.paths.stream().filter(path::equals).count(); }
    private UUID submit(UUID note) throws Exception { return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString()); }
    private void run(UUID job) { run(job,true); }
    private void run(UUID job,boolean analogy) {
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
        if(analogy) { assertTrue(analogyWorker.runOne());for(int i=0;i<10 && analogyWorker.runOne();i++) { } }
    }
    private void drain() { for(int i=0;i<100 && worker.runOne();i++) { } }
}
