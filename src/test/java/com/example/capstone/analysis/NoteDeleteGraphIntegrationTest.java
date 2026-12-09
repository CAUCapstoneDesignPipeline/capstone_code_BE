package com.example.capstone.analysis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.repository.AnalysisGraphRepository;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 노트 N을 지워도 N이 요청한 작업에 함께 든 다른 노트의 그래프는 남는다(#269).
 * 노트를 고치면 지금처럼 그 작업 전체가 다시 분석할 때까지 낡은 것으로 남는다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.worker-enabled=false","capstone.ai.execution.poll-ms=3600000"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class NoteDeleteGraphIntegrationTest extends ApiIntegrationSupport {
    static final java.nio.file.Path policy=policy();
    static java.nio.file.Path policy() { try { var p=java.nio.file.Files.createTempFile("note-delete-graph-policy-",".json");java.nio.file.Files.writeString(p,com.example.capstone.analysis.support.SyntheticPipelineServer.POLICY);return p; } catch(Exception e) { throw new IllegalStateException(e); } }
    @org.springframework.test.context.DynamicPropertySource static void config(org.springframework.test.context.DynamicPropertyRegistry p) { p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @org.junit.jupiter.api.AfterAll static void cleanupPolicy() throws Exception { java.nio.file.Files.delete(policy); }
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    @Autowired AnalysisWorkService work;
    @Autowired AnalysisGraphRepository graph;

    @Test void deletingRequesterKeepsOtherNotesConceptsAndRelationsFromItsJob() throws Exception {
        UUID a=note("A",null,"가나"),n=note("N",null,"다"),b=note("B",null,"라");
        String force=id(),mass=id(),speed=id();
        Work job=analyze(n,List.of(
                concept(a,"가속도",force,List.of(force)),concept(a,"힘",speed,List.of(speed)),relation(a,force,"가속도",speed,"힘"),
                concept(n,"질량",mass,List.of(mass)),concept(b,"시간",id(),List.of())));
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        assertNotNull(jdbc.queryForObject("select retracted_at from analysis_job where id=?",java.sql.Timestamp.class,job.id()));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_snapshot where job_id=? and note_id is null and freshness='stale'",Integer.class,job.id()));

        List<JsonNode> relations=graph.items(userId,"all",null,null,false,"relation");
        assertEquals(1,relations.size());assertEquals("active",relations.getFirst().path("status").asString());
        assertEquals("valid",relations.getFirst().path("evidence").get(0).path("status").asString());
        assertEquals(Set.of("가속도","힘","시간"),labels(graph.items(userId,"all",null,null,false,"concept")));
        assertEquals(Set.of("가속도","힘","시간"),labels(graph.topicKeywords(userId)));

        JsonNode noteGraph=json(call("GET","/api/notes/"+a+"/graph",null).andExpect(status().isOk()));
        assertEquals(Set.of("가속도","힘"),labels(noteGraph.path("concepts")));
        assertEquals("active",noteGraph.path("relations").get(0).path("status").asString());
        JsonNode none=json(call("GET","/api/graph/topics/none",null).andExpect(status().isOk()));
        assertEquals(Set.of("가속도","힘","시간"),labels(none.path("keywords")));
        assertEquals(1,none.path("edges").size());
    }

    @Test void editingAnotherNoteStillMakesTheWholeJobStale() throws Exception {
        UUID a=note("A",null,"가나"),n=note("N",null,"다"),b=note("B",null,"라");
        String force=id(),speed=id();
        analyze(n,List.of(concept(a,"가속도",force,List.of(force)),concept(a,"힘",speed,List.of(speed)),relation(a,force,"가속도",speed,"힘"),concept(b,"시간",id(),List.of())));
        call("PUT","/api/notes/"+b,"{\"title\":\"B\",\"body\":\"바뀐 본문\",\"version\":0}").andExpect(status().isOk());
        assertEquals("evidence_lost",graph.items(userId,"all",null,null,false,"relation").getFirst().path("status").asString());
        assertTrue(graph.items(userId,"all",null,null,false,"concept").isEmpty());
        // 고친 노트가 남아 있으면 다른 노트를 지워도 작업은 계속 낡은 것이다
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        assertEquals("evidence_lost",graph.items(userId,"all",null,null,false,"relation").getFirst().path("status").asString());
        assertTrue(graph.items(userId,"all",null,null,false,"concept").isEmpty());
        assertTrue(json(call("GET","/api/notes/"+a+"/graph",null)).path("concepts").isEmpty());
    }

    // 시드: 노트 N이 요청한 작업 하나에 다른 노트를 함께 넣고, 노트마다 개념·관계 항목을 둔다.
    record Spec(UUID note,String kind,String label,String id,List<String> aliases,String source,String sourceLabel,String target,String targetLabel) { }
    static Spec concept(UUID note,String label,String id,List<String> aliases) { return new Spec(note,"concept",label,id,aliases,null,null,null,null); }
    static Spec relation(UUID note,String source,String sourceLabel,String target,String targetLabel) { return new Spec(note,"relation",null,null,null,source,sourceLabel,target,targetLabel); }
    Work analyze(UUID requested,List<Spec> specs) {
        work.submit(userId,requested);Work job=work.claim();var docs=new HashMap<UUID,JsonNode>();
        for(JsonNode doc:job.documents()) docs.put(UUID.fromString(doc.path("noteId").asString()),doc);
        var items=new ArrayList<JsonNode>();int index=0;
        for(Spec spec:specs) {
            JsonNode doc=docs.get(spec.note());assertNotNull(doc,"작업에 든 노트");
            ObjectNode item=mapper.createObjectNode();item.put("id",id());item.set("snapshotId",doc.path("snapshotId"));item.put("kind",spec.kind());item.put("ref","x"+index++);
            ObjectNode value=item.putObject("value");
            if(spec.kind().equals("concept")) {
                value.put("id",spec.id()).put("label",spec.label()).putArray("mentions");
                if(!spec.aliases().isEmpty()) { var aliases=value.putArray("aliases");spec.aliases().forEach(aliases::add); }
            } else {
                value.put("id",id());value.putObject("source").put("id",spec.source()).put("label",spec.sourceLabel());value.putObject("target").put("id",spec.target()).put("label",spec.targetLabel());
                value.putObject("type").put("code","causes").put("label","원인");value.put("origin","extracted");value.put("status","active");value.put("asHypothesis",false);
                ObjectNode span=value.putArray("evidence").addObject().put("id",id());span.set("noteId",doc.path("noteId"));span.set("noteTitle",doc.path("title"));span.set("noteVersion",doc.path("noteVersion"));
                span.put("startOffset",0).put("endOffset",1).put("quote",doc.path("body").asString().substring(0,1)).put("status","valid");
            }
            items.add(item);
        }
        work.complete(job,new PipelineOutput(List.of(),items,List.of()));
        return job;
    }
    static String id() { return UUID.randomUUID().toString(); }
    static Set<String> labels(Iterable<JsonNode> rows) { var out=new java.util.HashSet<String>();rows.forEach(r -> out.add(r.path("label").asString()));return out; }
}
