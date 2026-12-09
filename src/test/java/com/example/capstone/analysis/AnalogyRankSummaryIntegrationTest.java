package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.client.AnalogyText;
import com.example.capstone.analysis.config.AnalogyProperties;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.support.RankSummarySupport;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalogyWorker;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 순위 요청의 후보 글에 구조 요약을 싣는 설정(capstone.ai.analogy.rank-summary=true, #260)을 켠 채로 흐름을 돌린다.
 * 설정이 꺼진 기본값은 AnalogyFlowIntegrationTest가 본다. 요약 행은 후보 문단마다 직접 심고, 질의 노트 A를 분석해 순위 요청을 붙잡아 읽는다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.analogy.readiness-cache=0s","capstone.ai.client.retry-base=0s",
        "capstone.developer.emails=dev@example.com","capstone.ai.analogy.candidate-limit=40","capstone.ai.analogy.heartbeat=1s","capstone.ai.analogy.rank-summary=true"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalogyRankSummaryIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { Path path=Files.createTempFile("synthetic-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorker worker;
    @Autowired AnalogyWorker analogyWorker;
    @Autowired AnalogyProperties properties;
    @MockitoBean AnalogyResultRepository analogyResults;

    @BeforeEach void reset() {
        server.mode="normal";server.readiness="ready";server.requests.clear();server.paths.clear();server.analogy.reset();server.analogyReady=true;
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
        jdbc.update("delete from analysis_analogy_run where status in ('queued','running')");
        jdbc.update("""
            insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status)
            select n.id,n.user_id,n.version,encode(sha256(convert_to(n.body,'UTF8')),'hex'),'analogy-segment-1','embeddings-bge-m3-1','ready' from note n
            on conflict(note_id) do update set note_version=excluded.note_version,body_sha256=excluded.body_sha256,status='ready',attempts=0
            """);
        jdbc.update("update feature_flag set enabled=true,audience='all' where key='analogy'");
        AnalogyFlowIntegrationTest.stubCardAvailability(analogyResults);
    }

    @Test void 켜짐_요약이_있는_후보는_요약을_없는_후보는_원문_앞_700자를_보내고_질의_문단은_원문이다() throws Exception {
        Fixture f=fixture();
        var summarized=Map.of(paragraph(f.b,"독점"),"독점 구조 요약 B",paragraph(f.c,"상한"),"상한 구조 요약 C");
        summarized.forEach((paragraph,text)->RankSummarySupport.seedSummary(jdbc,userId,paragraph,text));
        server.requests.clear();
        run(submit(f.a));
        var requests=RankSummarySupport.rankingRequests(server.requests);
        assertEquals(1,requests.size());
        int withSummary=0,withOriginal=0;
        for(JsonNode query:requests.getFirst().path("queries")) {
            assertEquals(RankSummarySupport.paragraphBody(jdbc,query.path("paragraphId").asString()),query.path("text").asString(),"질의 문단은 늘 원문");
            assertEquals(4,query.path("candidates").size());
            for(JsonNode candidate:query.path("candidates")) {
                UUID id=UUID.fromString(candidate.path("candidateId").asString());
                if(summarized.containsKey(id)) { assertEquals(summarized.get(id),candidate.path("text").asString());withSummary++; }
                else {
                    String original=RankSummarySupport.paragraphBody(jdbc,id.toString());
                    assertTrue(original.length()>700);
                    assertEquals(AnalogyText.cut(original,700),candidate.path("text").asString());withOriginal++;
                }
            }
        }
        assertEquals(2*2,withSummary);assertEquals(2*2,withOriginal);
    }

    @Test void 켜짐_문단이_바뀐_뒤에는_옛_요약을_쓰지_않고_원문을_보낸다() throws Exception {
        Fixture f=fixture();
        for(UUID paragraph:candidates(f)) RankSummarySupport.seedSummary(jdbc,userId,paragraph,"옛 요약 "+paragraph);
        server.requests.clear();
        run(submit(f.a));
        for(JsonNode query:RankSummarySupport.rankingRequests(server.requests).getFirst().path("queries"))
            for(JsonNode candidate:query.path("candidates")) assertTrue(candidate.path("text").asString().startsWith("옛 요약 "),"바뀌기 전에는 모든 후보가 요약");
        UUID oldB=paragraph(f.b,"독점");String oldSha=jdbc.queryForObject("select text_sha256 from note_paragraph where id=?",String.class,oldB);
        // B의 독점 절 글만 바꿔 다시 색인되게 한다. 상한 절과 C는 그대로다.
        int version=jdbc.queryForObject("select version from note where id=?",Integer.class,f.b);
        String edited=body(f.b).replace("첫째 줄은 독점에","고친 첫째 줄은 독점에");
        assertNotEquals(body(f.b),edited);
        call("PUT","/api/notes/"+f.b,mapper.writeValueAsString(Map.of("title","B","body",edited,"version",version))).andExpect(status().isOk());
        drainIdle();
        UUID newB=paragraph(f.b,"독점");
        String newSha=jdbc.queryForObject("select text_sha256 from note_paragraph where id=?",String.class,newB);
        assertNotEquals(oldSha,newSha);
        assertEquals(1,jdbc.queryForObject("select count(*) from analogy_memo where user_id=? and input_sha256=?",Integer.class,userId,RankSummarySupport.summaryKey(f.b,oldSha)),"옛 요약 행은 남아 있다");
        server.requests.clear();
        run(submit(f.a));
        var requests=RankSummarySupport.rankingRequests(server.requests);
        assertEquals(1,requests.size(),"후보 글이 달라졌으니 보관한 순위를 쓰지 않는다");
        int checked=0;
        for(JsonNode query:requests.getFirst().path("queries")) for(JsonNode candidate:query.path("candidates")) {
            UUID id=UUID.fromString(candidate.path("candidateId").asString());
            String text=candidate.path("text").asString();
            if(id.equals(newB)) { assertEquals(AnalogyText.cut(RankSummarySupport.paragraphBody(jdbc,newB.toString()),700),text);assertFalse(text.contains("옛 요약"));checked++; }
            else assertTrue(text.startsWith("옛 요약 "),"바뀌지 않은 문단의 요약은 그대로 쓴다");
        }
        assertEquals(2,checked);
    }

    @Test void 켜짐_같은_입력의_다시_도는_실행은_보관된_순위를_쓰고_요약이_덮어써지면_다시_보낸다() throws Exception {
        Fixture f=fixture();
        RankSummarySupport.seedSummary(jdbc,userId,paragraph(f.b,"독점"),"독점 구조 요약 B");
        server.requests.clear();
        run(submit(f.a));
        assertEquals(1,server.paths.stream().filter("/analogy/rankings"::equals).count());
        assertEquals(2,jdbc.queryForObject("select count(*) from analogy_memo where user_id=? and stage='ranking'",Integer.class,userId));
        server.paths.clear();server.requests.clear();
        run(submit(f.a));
        assertEquals(0,server.paths.stream().filter("/analogy/rankings"::equals).count(),"같은 입력이면 순위 호출이 나가지 않는다");
        // 후보 한 문단의 요약 글이 다른 글로 덮어써지면 보낸 글이 달라 순위를 다시 받는다.
        RankSummarySupport.seedSummary(jdbc,userId,paragraph(f.b,"독점"),"독점 다른 구조 요약 B");
        server.paths.clear();server.requests.clear();
        run(submit(f.a));
        assertEquals(1,server.paths.stream().filter("/analogy/rankings"::equals).count());
        var sent=new java.util.ArrayList<String>();
        for(JsonNode query:RankSummarySupport.rankingRequests(server.requests).getFirst().path("queries")) for(JsonNode candidate:query.path("candidates"))
            if(candidate.path("candidateId").asString().equals(paragraph(f.b,"독점").toString())) sent.add(candidate.path("text").asString());
        assertFalse(sent.isEmpty());
        sent.forEach(text->assertEquals("독점 다른 구조 요약 B",text));
    }

    /** 질의 노트 A(네트워크)와 다른 주제의 후보 노트 B·C(독점·상한 절, 700자를 넘는 글). 색인을 채운 뒤 요청을 비운다. */
    private Fixture fixture() throws Exception {
        UUID a=note("A",topic("네트워크"),AnalogyFlowIntegrationTest.body("개요","독점","상한"));
        UUID b=note("B",topic("운영체제"),RankSummarySupport.longBody("개요","독점","상한")),c=note("C",topic("데이터베이스"),RankSummarySupport.longBody("개요","독점","상한"));
        drainIdle();server.paths.clear();server.requests.clear();
        return new Fixture(a,b,c);
    }
    private record Fixture(UUID a,UUID b,UUID c) { }
    private UUID paragraph(UUID note,String marker) { return jdbc.queryForObject("select id from note_paragraph where note_id=? and heading_path->>0=?",UUID.class,note,marker+" 절"); }
    private List<UUID> candidates(Fixture f) { return jdbc.queryForList("select id from note_paragraph where note_id in (?,?)",UUID.class,f.b(),f.c()); }

    private UUID submit(UUID note) throws Exception { return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString()); }
    private void run(UUID job) {
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
    }
    private void drainIdle() { for(int i=0;i<100 && worker.runOne();i++) { } }
    private String body(UUID note) { return jdbc.queryForObject("select body from note where id=?",String.class,note); }
}
