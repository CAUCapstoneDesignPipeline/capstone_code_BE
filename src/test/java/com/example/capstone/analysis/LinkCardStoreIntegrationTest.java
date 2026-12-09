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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.service.LinkCardPublisher;
import com.example.capstone.analysis.service.LinkCardService;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.analysis.worker.LinkCardWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static com.example.capstone.analysis.LinkCardFlowIntegrationTest.A_BODY;
import static com.example.capstone.analysis.LinkCardFlowIntegrationTest.B_BODY;
import static com.example.capstone.analysis.LinkCardFlowIntegrationTest.linkRequests;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 실행 흐름이 실제 저장소(LinkCardService)로 카드를 저장하고 추천 조회에 보이는지(docs #92). AI 응답은 LinkCardFlowIntegrationTest와 같은 계약 예시 대역이다.
 * 답 대기 카드의 쌍은 다시 분석해도 후보에서 빠진다(api/rules.md "연결형 카드" 4단계).
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.link-cards.readiness-cache=0s","capstone.ai.client.retry-base=0s"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class LinkCardStoreIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=LinkCardFlowIntegrationTest.policy();
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorker worker;
    @Autowired LinkCardWorker linkWorker;
    @Autowired LinkCardPublisher publisher;

    @BeforeEach void reset() {
        linkRequests.clear();
        LinkCardFlowIntegrationTest.install(server);
        jdbc.update("update feature_flag set enabled=true,audience='all' where key='link_cards'");
    }

    @Test void 실제_저장소로_카드가_저장되고_추천_조회에_보인다() throws Exception {
        assertInstanceOf(LinkCardService.class,publisher);
        UUID network=topic("네트워크"),web=topic("웹");
        UUID a=note("재시도 정책",network,A_BODY),b=note("HTTP 메서드",web,B_BODY);
        analyze(b);
        UUID job=analyze(a);
        assertEquals(List.of("completed","1"),run(job,"status","cards"));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_link l join analysis_result r on r.id=l.result_id where r.job_id=? and r.kind='link'",Integer.class,job));

        JsonNode view=json(call("GET","/api/recommendation-jobs/"+job,null).andExpect(status().isOk()));
        assertEquals("completed",view.path("linkStatus").asString());assertEquals("RECOMMENDED",view.path("outcome").asString());
        JsonNode card=view.path("recommendations").valueStream().filter(c->"link".equals(c.path("kind").asString())).findFirst().orElseThrow();
        JsonNode ready=LinkCardFlowIntegrationTest.example("card-response-ready.json");
        assertEquals(ready.path("conclusion").asString(),card.path("conclusion").asString());
        assertEquals(a.toString(),card.path("evidenceA").path("noteId").asString());assertEquals(b.toString(),card.path("evidenceB").path("noteId").asString());
        assertEquals("derived",card.path("link").path("reach").asString());
        assertEquals(ready.path("sources").get(0).path("sourceUrl").asString(),card.path("externalKnowledge").path("sourceUrl").asString());
        JsonNode list=json(call("GET","/api/recommendations",null).andExpect(status().isOk())).path("recommendations");
        assertTrue(list.valueStream().anyMatch(item->card.path("id").equals(item.path("id")) && "link".equals(item.path("kind").asString())));

        // 다시 분석해도 답 대기 카드의 쌍은 후보에서 빠져 카드를 다시 만들지 않는다.
        linkRequests.clear();
        UUID again=analyze(a);
        assertEquals(List.of("completed","3","0"),run(again,"status","candidates","attempts"));
        assertTrue(linkRequests.stream().noneMatch(r->r[0].equals("/link-cards/cards")));
    }

    private UUID analyze(UUID note) throws Exception {
        UUID job=UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
        for(int i=0;i<5 && linkWorker.runOne();i++) { }
        return job;
    }
    private List<String> run(UUID job,String... columns) {
        var row=jdbc.queryForMap("select * from analysis_link_run where job_id=?",job);
        return java.util.Arrays.stream(columns).map(c->String.valueOf(row.get(c))).toList();
    }
}
