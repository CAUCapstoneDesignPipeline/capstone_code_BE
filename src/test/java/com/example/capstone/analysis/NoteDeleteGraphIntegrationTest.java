package com.example.capstone.analysis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import com.example.capstone.analysis.service.AnalysisAliasService;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 노트 N을 지워도 N이 요청한 작업에 함께 든 다른 노트의 그래프는 남고, N의 개념을 거쳐 묶인 개념은 풀린다(#269).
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

    @Test void mergeThroughDeletedNoteIsSplitAndOtherMergesStay() throws Exception {
        UUID a=note("A",null,"가나"),n=note("N",null,"다"),b=note("B",null,"라마"),c=note("C",null,"바");
        // 운동량(A)·모멘텀(N)·충격량(B)은 N을 거쳐 하나로 묶였고, 에너지(A)·일(C)은 N 없이 묶였다
        List<String> group=sorted(id(),id(),id()),other=sorted(id(),id());
        String root=group.getFirst(),root2=other.getFirst(),time=id();
        Work job=analyze(n,List.of(
                concept(a,"운동량",root,group),concept(a,"에너지",root2,other),relation(a,root,"운동량",root2,"에너지"),
                concept(n,"모멘텀",root,group),
                concept(b,"충격량",root,group),concept(b,"시간",time,List.of(time)),relation(b,root,"충격량",time,"시간"),
                concept(c,"일",root2,other)));
        JsonNode before=json(call("GET","/api/graph/topics/none",null).andExpect(status().isOk()));
        assertEquals(Set.of("모멘텀","에너지","시간"),labels(before.path("keywords")));
        assertEquals(4,json(call("GET","/api/graph?scope=all",null)).path("edges").size());

        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        UUID snapA=snapshot(job,a),snapB=snapshot(job,b);
        String splitA=md5Uuid(root+":"+snapA),splitB=md5Uuid(root+":"+snapB);
        JsonNode momentum=item(snapA,"concept","운동량"),impulse=item(snapB,"concept","충격량");
        assertEquals(splitA,momentum.path("id").asString());assertEquals(List.of(splitA),strings(momentum.path("aliases")));
        assertEquals(splitB,impulse.path("id").asString());assertEquals(List.of(splitB),strings(impulse.path("aliases")));
        assertEquals(splitA,relationOf(snapA).path("source").path("id").asString());assertEquals(root2,relationOf(snapA).path("target").path("id").asString());
        assertEquals(splitB,relationOf(snapB).path("source").path("id").asString());assertEquals(time,relationOf(snapB).path("target").path("id").asString());
        // N을 거치지 않은 합치기는 그대로다
        assertEquals(root2,item(snapA,"concept","에너지").path("id").asString());assertEquals(other,strings(item(snapA,"concept","에너지").path("aliases")));
        assertEquals(root2,item(snapshot(job,c),"concept","일").path("id").asString());assertEquals(other,strings(item(snapshot(job,c),"concept","일").path("aliases")));

        Map<String,String> mapping=AnalysisAliasService.mapping(graph.aliases(userId));
        assertNotEquals(mapping.getOrDefault(splitA,splitA),mapping.getOrDefault(splitB,splitB));
        assertEquals(mapping.get(root2),mapping.get(other.getLast()));

        JsonNode graphA=json(call("GET","/api/notes/"+a+"/graph",null).andExpect(status().isOk())),graphB=json(call("GET","/api/notes/"+b+"/graph",null));
        assertEquals(Set.of(splitA,root2),ids(graphA.path("concepts")));assertEquals(Set.of(splitB,time),ids(graphB.path("concepts")));
        assertEquals(Set.of(splitA+">"+root2),endpoints(graphA.path("relations")));assertEquals(Set.of(splitB+">"+time),endpoints(graphB.path("relations")));
        assertEquals("active",graphA.path("relations").get(0).path("status").asString());assertEquals("active",graphB.path("relations").get(0).path("status").asString());

        JsonNode none=json(call("GET","/api/graph/topics/none",null).andExpect(status().isOk()));
        assertEquals(Set.of("운동량","충격량","에너지","시간"),labels(none.path("keywords")));
        var ids=new HashMap<String,String>();none.path("keywords").forEach(k -> ids.put(k.path("label").asString(),k.path("id").asString()));
        none.path("keywords").forEach(k -> assertEquals(k.path("label").asString().equals("에너지")?2:1,k.path("documents").size(),k.path("label").asString()));
        var edges=new java.util.HashSet<Set<String>>();none.path("edges").forEach(e -> edges.add(Set.of(e.path("sourceId").asString(),e.path("targetId").asString())));
        assertEquals(Set.of(Set.of(ids.get("운동량"),ids.get("에너지")),Set.of(ids.get("충격량"),ids.get("시간"))),edges);

        // 페이지 그래프: A와 B는 이제 키워드를 공유하지 않고, A와 C는 N 없이 묶인 에너지·일을 계속 공유한다
        JsonNode pages=json(call("GET","/api/graph?scope=all",null).andExpect(status().isOk()));
        var pageEdges=new java.util.HashSet<Set<String>>();pages.path("edges").forEach(e -> pageEdges.add(Set.of(e.path("sourceId").asString(),e.path("targetId").asString())));
        assertEquals(Set.of(Set.of(a.toString(),c.toString())),pageEdges);
    }

    @Test void deletingAnalyzedNoteKeepsRunningJobWithoutItInItsInput() throws Exception {
        UUID x=note("X",null,"가나");
        work.submit(userId,x);Work running=work.claim();
        UUID n=note("N",null,"다");
        // N의 작업은 그래프 항목 없이 끝나 revision을 올리지 않는다. 지우면 물린 작업이 된다.
        work.submit(userId,n);Work requested=work.claim();
        assertEquals(n,requested.noteId());
        assertTrue(work.complete(requested,new PipelineOutput(List.of(),List.of(),List.of())));
        long revision=graphRevision();

        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        assertNotNull(jdbc.queryForObject("select retracted_at from analysis_job where id=?",java.sql.Timestamp.class,requested.id()));
        assertEquals(revision+1,graphRevision());
        assertTrue(work.current(running));
        assertEquals("running",lifecycle(running));
        assertTrue(work.complete(running,new PipelineOutput(List.of(),List.of(),List.of())));
        assertEquals("succeeded",lifecycle(running));
        assertEquals(0,jdbc.queryForObject("select analysis_supersede_streak from note where id=?",Integer.class,x));
    }

    @Test void deletingAnalyzedNoteSupersedesRunningJobThatReadsIt() throws Exception {
        UUID n=note("N",null,"다");
        work.submit(userId,n);Work requested=work.claim();
        assertTrue(work.complete(requested,new PipelineOutput(List.of(),List.of(),List.of())));
        UUID x=note("X",null,"가나");
        work.submit(userId,x);Work running=work.claim();
        assertNotNull(snapshot(running,n));

        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        assertEquals("superseded",lifecycle(running));
        assertFalse(work.current(running));
        assertTrue(jdbc.queryForObject("select analysis_rerequested from note where id=?",Boolean.class,x));
    }

    @Test void graphPublishedByAnotherJobStillSupersedesAfterDeletion() throws Exception {
        UUID x=note("X",null,"가나");
        work.submit(userId,x);Work running=work.claim();
        UUID n=note("N",null,"다"),m=note("M",null,"라");
        work.submit(userId,n);Work requested=work.claim();
        assertTrue(work.complete(requested,new PipelineOutput(List.of(),List.of(),List.of())));
        // 다른 작업이 그래프를 게시하면 지금처럼 실행 중인 작업은 낡은 것이 된다. 그 뒤의 삭제가 이를 되살리지 않는다.
        analyze(m,List.of(concept(m,"시간",id(),List.of())));
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        assertFalse(work.current(running));
        assertEquals("superseded",lifecycle(running));
    }

    long graphRevision() { return jdbc.queryForObject("select graph_revision from app_user where id=?",Long.class,userId); }
    String lifecycle(Work job) { return jdbc.queryForObject("select lifecycle_state from analysis_job where id=?",String.class,job.id()); }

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
    UUID snapshot(Work job,UUID note) { return jdbc.queryForObject("select id from analysis_snapshot where job_id=? and original_note_id=?",UUID.class,job.id(),note); }
    JsonNode item(UUID snapshot,String kind,String label) throws Exception {
        return mapper.readTree(jdbc.queryForObject("select value::text from analysis_graph_item where snapshot_id=? and kind=? and value->>'label'=?",String.class,snapshot,kind,label));
    }
    JsonNode relationOf(UUID snapshot) throws Exception { return mapper.readTree(jdbc.queryForObject("select value::text from analysis_graph_item where snapshot_id=? and kind='relation'",String.class,snapshot)); }
    String md5Uuid(String text) { return jdbc.queryForObject("select md5(?)::uuid::text",String.class,text); }
    static String id() { return UUID.randomUUID().toString(); }
    static List<String> sorted(String... ids) { return java.util.Arrays.stream(ids).sorted().toList(); }
    static List<String> strings(JsonNode array) { var out=new ArrayList<String>();array.forEach(v -> out.add(v.asString()));return out; }
    static Set<String> labels(Iterable<JsonNode> rows) { var out=new java.util.HashSet<String>();rows.forEach(r -> out.add(r.path("label").asString()));return out; }
    static Set<String> ids(JsonNode rows) { var out=new java.util.HashSet<String>();rows.forEach(r -> out.add(r.path("id").asString()));return out; }
    static Set<String> endpoints(JsonNode relations) { var out=new java.util.HashSet<String>();relations.forEach(r -> out.add(r.path("source").path("id").asString()+">"+r.path("target").path("id").asString()));return out; }
}
