package com.example.capstone.analysis;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /analysis/batch가 AI가 켜진 서버에서 노트마다 일괄 작업을 만들고 진행 현황을 함께 주는지(#216). */
@SpringBootTest(properties = {"capstone.ai.execution.readiness-cache=0s", "capstone.ai.enabled=true", "capstone.ai.execution.budget-microunits=1000",
        "capstone.ai.execution.currency=KRW", "capstone.ai.execution.required-profiles=fixture", "capstone.ai.execution.worker-enabled=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(AnalysisBatchAcceptIntegrationTest.PipelineConfig.class)
class AnalysisBatchAcceptIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server = server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only", 2097152); } catch (Exception e) { throw new IllegalStateException(e); } }
    @TestConfiguration static class PipelineConfig {
        @Bean @Primary AnalysisPipeline pipeline() { return work -> new PipelineOutput(List.of(), List.of(), List.of()); }
    }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry registry) {
        registry.add("capstone.ai.client.base-url", () -> server.baseUri().toString());
        registry.add("capstone.ai.client.service-token", () -> "synthetic-token-only");
    }

    @BeforeEach void flags() {
        server.clearRequests();
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='folder_link'");
    }

    @Test void 본문이_없으면_분석되지_않은_내_노트_전부를_접수하고_다시_보내면_0이다() throws Exception {
        UUID a = note("a", null, "가"), b = note("b", null, "나");
        note("빈 노트", null, " ");
        note("남의 것과 무관", null, "다");
        call("POST", "/api/notes", "{\"title\":\"남의 노트\",\"body\":\"x\"}", otherBearer).andExpect(status().isCreated());
        ready();
        JsonNode batch = json(call("POST", "/api/analysis/batch", null).andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", "no-store")));
        assertThat(batch.path("accepted").asInt()).isEqualTo(3);
        JsonNode progress = batch.path("progress");
        assertThat(progress.path("noteCount").asInt()).isEqualTo(4);
        assertThat(progress.path("waitingCount").asInt()).isEqualTo(3);
        assertThat(progress.path("excludedCount").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForList("select queue_class from analysis_job where user_id=?", String.class, userId)).containsOnly("batch");
        assertThat(jdbc.queryForObject("select count(*) from analysis_job where user_id=?", Integer.class, otherId)).isZero();
        // 접수할 때는 비교 묶음을 만들지 않는다.
        assertThat(jdbc.queryForObject("select count(*) from analysis_snapshot where user_id=?", Integer.class, userId)).isZero();

        ready();
        assertThat(json(call("POST", "/api/analysis/batch", "{\"noteIds\":[\"" + a + "\",\"" + b + "\"]}").andExpect(status().isAccepted()))
                .path("accepted").asInt()).isZero();
        // 기다리던 노트를 노트 하나 요청으로 다시 보내면 새 작업이 생기지 않고 단건으로 올라간다.
        ready();
        JsonNode single = json(call("POST", "/api/notes/" + a + "/recommendation-jobs", null).andExpect(status().isAccepted()));
        assertThat(jdbc.queryForObject("select count(*) from analysis_job where note_id=?", Integer.class, a)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select queue_class from analysis_job where id=?::uuid", String.class, single.path("id").asString())).isEqualTo("single");
    }

    private void ready() {
        server.enqueue(new ScriptedAiServer.Reply(200, "{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"fixture\"]}", Map.of()));
    }
}
