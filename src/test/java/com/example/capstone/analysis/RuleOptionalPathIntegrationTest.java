package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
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
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.GraphAnalysisPipeline;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;

/** 합성 규칙 없이 내용으로 판정하는 설명 검증(explanation-hybrid-3)이면 규칙 없는 경로도 검증을 통과해 추천이 된다. */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW","capstone.ai.execution.worker-enabled=false",
        "capstone.ai.pipeline.profiles.verify-explanation=explanation-hybrid-3"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class RuleOptionalPathIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { Path path=Files.createTempFile("synthetic-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorkService work;
    @Autowired GraphAnalysisPipeline pipeline;
    @Autowired AiPipelineConfiguration configuration;
    @BeforeEach void reset() { server.mode="no-rule";server.requests.clear(); }
    void execute(UUID note) throws Exception {
        var job=json(call("POST","/api/notes/"+note+"/analysis",null));var claimed=work.claim();assertEquals(job.path("id").asString(),claimed.id().toString());
        work.complete(claimed,pipeline.run(claimed));assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,claimed.id()));
    }
    @Test void ruleLessPathIsVerifiedOnContentAndBecomesARecommendation() throws Exception {
        assertTrue(configuration.ruleOptional());
        UUID first=note("앞",null,"A>B");note("뒤",null,"B>C");execute(first);
        assertTrue(server.requests.stream().anyMatch(r->r.has("explanation") && r.path("profileVersion").asString().equals("explanation-hybrid-3")));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where user_id=? and soundness='sound' and detail->>'hypothesis'='false' and detail->'path'->'proposedTypeCode' = 'null'::jsonb",Integer.class,userId));
        assertEquals(1,json(call("GET","/api/candidates",null)).path("results").size());
    }
}
