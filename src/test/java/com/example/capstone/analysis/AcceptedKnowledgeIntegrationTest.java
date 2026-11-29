package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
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
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.GraphAnalysisPipeline;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** "이해함"으로 받아들인 지식(#142)을 AI note-links 요청에 싣고, AI가 살아 있다고 답한 것만 그래프의 generated 키워드로 둔다. */
@SpringBootTest(properties={"capstone.ai.accepted-knowledge.enabled=true","capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW","capstone.ai.execution.worker-enabled=false"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AcceptedKnowledgeIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { Path path=Files.createTempFile("accepted-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorkService work;
    @Autowired GraphAnalysisPipeline pipeline;

    @Test void understoodKnowledgeIsSentAndShownAsGeneratedKeywordUntilEvidenceIsLost() throws Exception {
        UUID first=note("앞",null,"A>B"),second=note("뒤",null,"B>C");
        execute(first);
        assertTrue(linkRequests().stream().noneMatch(r->r.has("accepted")),"받아들인 지식이 없으면 필드를 보내지 않는다");
        List<UUID> cards=jdbc.queryForList("select distinct recommendation_id from analysis_result where user_id=? and soundness='sound'",UUID.class,userId);
        assertEquals(1,cards.size());

        // known·confused는 보내지 않는다.
        feedback(cards.get(0),"confused");execute(first);
        assertTrue(linkRequests().stream().noneMatch(r->r.has("accepted")));assertEquals(List.of(),generated());

        feedback(cards.get(0),"understood");execute(first);
        JsonNode sent=linkRequests().getLast().path("accepted");assertEquals(1,sent.size(),linkRequests().getLast().toString());
        assertEquals(cards.get(0).toString(),sent.get(0).path("id").asString());
        assertEquals(List.of("A","B","C"),mapper.treeToValue(sent.get(0).path("labels"),List.class));
        var sourceNotes=new ArrayList<String>();sent.get(0).path("sources").forEach(s->sourceNotes.add(s.path("noteId").asString()));
        assertTrue(sourceNotes.containsAll(List.of(first.toString(),second.toString())),sourceNotes.toString());
        JsonNode keyword=generated().get(0);assertEquals(1,generated().size());
        assertEquals("A · C",keyword.path("label").asString());
        var documents=new ArrayList<String>();keyword.path("documents").forEach(d->documents.add(d.path("noteId").asString()));
        assertEquals(java.util.Set.of(first.toString(),second.toString()),java.util.Set.copyOf(documents));
        String id=keyword.path("id").asString();execute(first);assertEquals(id,generated().get(0).path("id").asString(),"같은 지식은 분석마다 같은 키워드다");
        assertTrue(json(call("GET","/api/graph/topics/none",null,otherBearer)).path("keywords").isEmpty());

        // 근거 문장이 노트에서 사라지면 다음 분석부터 재료에서 빠진다.
        call("PUT","/api/notes/"+second,mapper.writeValueAsString(Map.of("title","뒤","body","Q>R","version",0))).andExpect(status().isOk());
        execute(first);
        assertFalse(linkRequests().getLast().has("accepted"));assertEquals(List.of(),generated());

        // 같은 문장이 자리를 옮겨 다시 생기면 새 위치로 보내고 키워드가 되살아난다.
        call("PUT","/api/notes/"+second,mapper.writeValueAsString(Map.of("title","뒤","body","Z>Y B>C","version",1))).andExpect(status().isOk());
        execute(first);
        JsonNode moved=null;for(JsonNode source:linkRequests().getLast().path("accepted").get(0).path("sources")) if(source.path("noteId").asString().equals(second.toString())) moved=source;
        assertEquals(4,moved.path("startOffset").asInt());assertEquals(1,generated().size());
    }

    private void feedback(UUID card,String action) throws Exception {
        call("POST","/api/recommendations/"+card+"/feedback","{\"action\":\""+action+"\"}").andExpect(status().isNoContent());
    }
    private List<JsonNode> linkRequests() { return server.requests.stream().filter(r->r.has("candidates") && r.has("k")).toList(); }
    private List<JsonNode> generated() throws Exception {
        var out=new ArrayList<JsonNode>();
        for(JsonNode keyword:json(call("GET","/api/graph/topics/none",null).andExpect(status().isOk())).path("keywords")) if("generated".equals(keyword.path("origin").asString())) out.add(keyword);
        return out;
    }
    private void execute(UUID note) throws Exception {
        var result=call("POST","/api/notes/"+note+"/analysis",null);assertEquals(202,result.andReturn().getResponse().getStatus(),result.andReturn().getResponse().getContentAsString());
        UUID job=UUID.fromString(json(result).path("id").asString());var claimed=work.claim();assertEquals(job,claimed.id());
        work.complete(claimed,pipeline.run(claimed));assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
    }
}
