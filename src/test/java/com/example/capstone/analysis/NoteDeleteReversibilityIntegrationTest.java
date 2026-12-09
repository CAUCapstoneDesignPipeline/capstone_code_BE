package com.example.capstone.analysis;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.GraphAnalysisPipeline;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 노트 N을 지울 때의 규칙(#269, 좁힌 설계). N이 요청한 작업만 물리고 그 작업의 답하지 않은 추천은 모든 조회에서 빠진다.
 * N을 입력으로 함께 본 다른 작업의 그래프 항목은 계속 쓰고, N의 개념을 거쳐 합쳐진 개념은 푼다. 다시 분석하지 않는다.
 * 분석은 합성 AI와 실제 파이프라인(선점→실행→게시)으로 돌리고, 보이는 조회는 모두 HTTP로 읽어 JSON 그대로 비교한다.
 *
 * 합성 AI(SyntheticPipelineServer)는 입력이 같으면 같은 답을 낸다. A·B는 계산 사실 고정 문서(다익스트라·인덱스 힙)라
 * 어느 작업이든 두 노트를 함께 보면 A–B 도출 결론을 내고, 그 근거는 A·B만 인용한다(N은 사실이 없다).
 * N 이전에는 그 결론을 "이미 아는 내용"(known)으로 판정하게 두고, N을 더한 뒤로는 새 결론(sound)으로 판정하게 바꾼다.
 * 그래서 N의 작업이 A·B만 인용하는 새 추천을 내고, 그 추천은 근거 소실 규칙(N을 인용한 결과만)으로는 빠지지 않는다.
 * 지운 뒤에는 AI를 부르지 않아야 하므로(검사한다) 판정 설정은 비교에 영향을 주지 않는다.
 * 키워드 모드로 A·B·N 모두에 개념을 뽑아 주제·페이지·노트 그래프와 검색에도 N이 흔적을 남기게 한다.
 * N의 개념(힙·트리)은 A·B에 없는 표기라 시나리오 1~3에서는 N을 거친 합치기가 없다. 합치기는 시나리오 4가 따로 본다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW","capstone.ai.execution.worker-enabled=false"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class NoteDeleteReversibilityIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { var path=Files.createTempFile("reversibility-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    @Autowired AnalysisWorkService work;
    @Autowired GraphAnalysisPipeline pipeline;

    /** 그래프 개념으로 뽑을 낱말. 큐·키·간선·정점·우선순위는 A·B 본문에, 힙·트리는 N 본문에만 글자 그대로 있다. */
    static final List<String> KEYWORDS=List.of("큐","키","간선","정점","우선순위","힙","트리");
    static final String N_BODY="힙과 트리를 다시 정리한 메모";
    UUID algorithms,structures,a,b;

    @BeforeEach void reset() {
        server.mode="normal";server.calculation=true;server.calculationState="known";server.keywords=KEYWORDS;server.roleLabel=null;server.requests.clear();server.paths.clear();
        server.sameLabels.clear();
        jdbc.update("update feature_flag set enabled=true where key='graph_v2'");
    }

    // ---- 시나리오 ----

    /**
     * 시나리오 1. A·B를 분석한 뒤 N을 더해 분석하면 N의 작업이 A·B를 함께 보고 A–B 추천을 낸다. N을 지우면 모든 조회가 N 이전과 같고,
     * 지운 뒤로는 분석 접수도 AI 호출도 없다. A·B의 그래프는 이제 N의 작업에서 나오지만 합성 AI의 추출이 같아 N 이전과 같다.
     */
    @Test void addingAnalysingAndDeletingANoteRestoresEveryRead() throws Exception {
        baseline();
        var s0=capture();
        UUID n=addAndAnalyseN();
        UUID nJob=latestJob(n);
        assertNotEquals(s0.get("recommendations"),capture().get("recommendations"),"전제: N의 작업이 A·B만 인용한 새 추천을 낸다");

        int calls=aiCalls();Set<UUID> jobs=jobIds();
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        var s1=capture();

        assertAll(
                ()->assertEquals(calls,aiCalls(),"지운 뒤 AI 호출 없음: "+server.paths.subList(Math.min(calls,server.paths.size()),server.paths.size())),
                ()->assertEquals(jobs,jobIds(),"지운 뒤 새 분석 작업 없음"),
                ()->assertEquals(List.of(),queuedNotes(),"대기 중인 분석 없음"),
                ()->assertEquals(0,jdbc.queryForObject("select count(*) from note where user_id=? and analysis_rerequested",Integer.class,userId),"이어 실행 표시 없음"),
                ()->assertEquals(Set.of(nJob),retractedJobs(),"N이 요청한 작업만 물린다"),
                ()->assertSameReads(s0,s1));
    }

    /**
     * 시나리오 2. N이 있을 때 A를 고쳐 다시 분석하면 그 분석은 N을 입력으로 본다. N을 지워도 A의 작업은 물리지 않고 다시 접수하지도 않는다.
     * A는 자기 최근 작업을 그대로 보이고, A·B의 조회는 N을 지우기 직전과 같다(그 작업의 결과는 N을 인용하지 않아 근거 소실도 없다).
     */
    @Test void deletingNKeepsTheLiveAnalysisOfANoteThatSawN() throws Exception {
        baseline();
        UUID n=addAndAnalyseN();
        UUID nJob=latestJob(n);
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","다익스트라","body",body(0)+"\n연산 순서를 다시 적어 둔다","version",0))).andExpect(status().isOk());
        UUID rerun=execute(a);
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_snapshot where job_id=? and original_note_id=?",Integer.class,rerun,n),"전제: A의 재분석이 N을 입력으로 봤다");
        var before=capture();

        int calls=aiCalls();Set<UUID> jobs=jobIds();
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        var s1=capture();

        assertAll(
                ()->assertEquals(calls,aiCalls(),"지운 뒤 AI 호출 없음"),
                ()->assertEquals(jobs,jobIds(),"지운 뒤 새 분석 작업 없음"),
                ()->assertEquals(List.of(),queuedNotes(),"다시 접수하지 않는다"),
                ()->assertEquals(Set.of(nJob),retractedJobs(),"A의 재분석은 N을 입력으로 봤어도 물리지 않는다"),
                ()->assertEquals(rerun.toString(),s1.get("analysis:"+a).path("job").path("id").asString(),"A는 자기 최근 작업을 보인다"),
                ()->assertTrue(s1.get("noteGraph:"+a).path("concepts").size()>0,"A의 그래프는 N을 함께 본 재분석에서 나온다: "+s1.get("noteGraph:"+a)),
                ()->assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result where job_id=? and freshness='evidence_lost'",Integer.class,rerun),
                        "A의 재분석 결과는 N을 인용하지 않아 근거 소실이 아니다"),
                ()->assertSameReads(only(before,a,b),only(s1,a,b)));
    }

    /** 시나리오 3. N이 있을 때 A–B 추천에 "이해함"으로 답하고 N을 지우면 답한 주장과 그래프 v2의 연결은 남고 나머지는 N 이전과 같다. */
    @Test void answeredClaimSurvivesDeletionAndEverythingElseIsRestored() throws Exception {
        baseline();
        var s0=capture();
        UUID n=addAndAnalyseN();
        String conclusion=server.derivationFixture.path("response").path("derivations").valueStream().filter(d->d.path("dependsOn").isNull()).findFirst().orElseThrow().path("conclusion").asString();
        JsonNode open=json(call("GET","/api/recommendations",null).andExpect(status().isOk())).path("recommendations");
        JsonNode claim=open.valueStream().filter(r->r.path("conclusion").asString().equals(conclusion)).findFirst().orElseThrow(()->new AssertionError("A–B 추천이 없다: "+open));
        assertEquals(Set.of(a.toString(),b.toString()),Set.of(claim.path("evidenceA").path("noteId").asString(),claim.path("evidenceB").path("noteId").asString()),"전제: 추천은 A·B만 인용한다");
        String id=claim.path("id").asString();
        call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
        var answered=capture();
        assertTrue(answered.get("candidates").path("results").valueStream().anyMatch(r->r.path("conclusion").asString().equals(conclusion) && r.path("reviewStatus").asString().equals("accepted")),
                "전제: 답한 주장이 발견 목록에 보인다: "+answered.get("candidates"));

        int calls=aiCalls();
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        var s1=capture();

        JsonNode bridges=s1.get("graphV2").path("bridges");
        var expected=new LinkedHashMap<>(s0);
        expected.put("graphV2",graphV2WithAnswers(s0.get("graphV2"),answered.get("graphV2")));
        // 답과 검토 이력은 지우지 않는다(api/rules.md "삭제와 탈퇴"). 답한 뒤 그대로여야 한다.
        expected.put("reviews",answered.get("reviews"));
        // 답한 주장은 보이던 자리에 그대로 남는다. 발견 목록(/api/candidates)은 답한(accepted) 주장도 보여 주므로
        // N 이전 목록에 답한 주장이 답한 직후 모습으로 더해진다. N의 작업이 낸 답하지 않은 주장은 빠진다.
        expected.put("candidates",candidatesWithAnswers(s0.get("candidates"),answered.get("candidates")));
        assertAll(
                ()->assertEquals(calls,aiCalls(),"지운 뒤 AI 호출 없음"),
                ()->assertEquals(List.of(),queuedNotes(),"대기 중인 분석 없음"),
                ()->assertEquals(1,bridges.size(),bridges.toString()),
                ()->assertEquals(id,bridges.path(0).path("id").asString()),
                ()->assertEquals("understood",bridges.path(0).path("status").asString()),
                ()->assertSameReads(expected,s1));
    }

    /**
     * 시나리오 4. A의 개념(간선)과 B의 개념(원소)은 표기가 달라 따로 있다. N의 개념(다리)은 합성 AI가 둘 다와 같다고 판정해
     * N의 작업에서 셋이 한 개념으로 합쳐진다. N을 지우면 그 합치기가 풀려 주제 그래프와 검색이 N 이전처럼 두 키워드를 따로 보인다.
     */
    @Test void conceptsMergedOnlyThroughNAreSplitWhenNIsDeleted() throws Exception {
        server.keywords=List.of("간선","원소","다리");
        server.sameLabels.add(Set.of("간선","다리"));server.sameLabels.add(Set.of("원소","다리"));
        baseline();
        var s0=galaxy();
        assertEquals(Set.of("간선"),labels(s0.get("galaxy:"+algorithms)),"전제: N 이전에는 A의 주제에 간선만 있다: "+s0.get("galaxy:"+algorithms));
        assertEquals(Set.of("원소"),labels(s0.get("galaxy:"+structures)),"전제: N 이전에는 B의 주제에 원소만 있다: "+s0.get("galaxy:"+structures));

        UUID n=note("다리 메모",algorithms,"다리를 놓는 메모");
        UUID nJob=execute(n);
        assertEquals(Set.of(a,b,n),new HashSet<>(jdbc.queryForList("select original_note_id from analysis_snapshot where job_id=?",UUID.class,nJob)),"전제: N의 작업은 A·B를 입력으로 본다");
        assertEquals(1,jdbc.queryForObject("select count(distinct value->>'id') from analysis_graph_item where job_id=? and kind='concept'",Integer.class,nJob),"전제: N의 작업에서 세 개념이 한 뿌리로 합쳐진다");
        var merged=galaxy();
        assertNotEquals(s0.get("galaxy"),merged.get("galaxy"),"전제: N이 있으면 주제 그래프의 키워드가 합쳐진다");

        int calls=aiCalls();
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        var s1=galaxy();
        assertAll(
                ()->assertEquals(calls,aiCalls(),"지운 뒤 AI 호출 없음"),
                ()->assertEquals(List.of(),queuedNotes(),"대기 중인 분석 없음"),
                ()->assertEquals(2,jdbc.queryForObject("select count(distinct value->>'id') from analysis_graph_item where job_id=? and kind='concept'",Integer.class,nJob),
                        "N의 작업에 남은 A·B 개념은 뿌리가 갈린다"),
                ()->assertSameReads(s0,s1));
    }

    /**
     * 기존 계정 소급(V37): 요청 노트가 이미 지워진 성공 작업만 물린 작업이 된다. 같은 노트의 실패한 작업과,
     * 지운 노트를 입력으로 봤지만 다른 노트가 요청한 작업은 물리지 않는다.
     * 이 저장소에서는 노트를 지울 때 표시하므로, 지운 뒤 표시를 지워 V37 이전 상태로 돌리고 마이그레이션 파일의 UPDATE 문을 그대로 다시 실행한다.
     */
    @Test void migrationBackfillMarksOnlySucceededJobsWhoseRequesterIsGone() throws Exception {
        baseline();
        UUID n=addAndAnalyseN();
        UUID nJob=latestJob(n);
        // N이 있을 때 A가 요청한 성공 작업. N을 입력으로 봤다.
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","다익스트라","body",body(0)+"\n연산 순서를 다시 적어 둔다","version",0))).andExpect(status().isOk());
        UUID sawN=execute(a);
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_snapshot where job_id=? and original_note_id=?",Integer.class,sawN,n));
        // N이 요청했지만 실패한 작업. 소급 대상이 아니다.
        UUID failed=submit(n);
        jdbc.update("update analysis_job set status='failed',lifecycle_state='failed',failure_code='TIMEOUT',finished_at=clock_timestamp(),lease_token=null,lease_until=null where id=?",failed);
        call("DELETE","/api/notes/"+n,null).andExpect(status().isNoContent());
        jdbc.update("update analysis_job set retracted_at=null where user_id=?",userId);

        for(String statement:migrationUpdates()) jdbc.update(statement);

        var retracted=retractedJobs();
        assertAll(
                ()->assertTrue(retracted.contains(nJob),"N이 요청한 성공 작업은 소급해 물린다"),
                ()->assertFalse(retracted.contains(failed),"실패한 작업은 소급하지 않는다"),
                ()->assertFalse(retracted.contains(sawN),"N을 입력으로 봤어도 A가 요청한 작업은 물리지 않는다"),
                ()->assertEquals(Set.of(nJob),retracted,"요청 노트가 지워진 성공 작업만 물린다"));
    }

    // ---- 준비 ----

    /** 주제 둘에 A(다익스트라)·B(인덱스 힙)를 두고 각각 분석한다. 도출 결론은 "이미 아는 내용"이라 추천이 없다. */
    void baseline() throws Exception {
        algorithms=topic("알고리즘");structures=topic("자료구조");
        a=note("다익스트라",algorithms,body(0));b=note("인덱스 힙",structures,body(1));
        execute(a);execute(b);
        assertEquals(List.of(),queuedNotes());
    }
    /** N을 A의 주제에 더하고 분석한다. 이 작업부터 도출 결론을 새 결론으로 판정한다. */
    UUID addAndAnalyseN() throws Exception {
        server.calculationState="sound";
        UUID n=note("힙 메모",algorithms,N_BODY);
        UUID job=execute(n);
        assertEquals(Set.of(a,b,n),new HashSet<>(jdbc.queryForList("select original_note_id from analysis_snapshot where job_id=?",UUID.class,job)),"전제: N의 작업은 A·B를 입력으로 본다");
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id where e.job_id=? and s.original_note_id=?",Integer.class,job,n),
                "전제: N의 작업 결과는 N을 인용하지 않는다");
        assertTrue(jdbc.queryForObject("select count(*) from analysis_result where job_id=? and derivation_status='conclusion' and soundness='sound'",Integer.class,job)>0,"전제: N의 작업이 A–B 결론을 낸다");
        return n;
    }
    String body(int i) { return server.derivationFixture.path("request").path("documents").get(i).path("body").asString(); }
    UUID submit(UUID note) throws Exception { return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString()); }
    /** 실제 파이프라인으로 한 작업을 끝까지 돌린다(선점 → 합성 AI 호출 → 게시). */
    UUID execute(UUID note) throws Exception {
        UUID id=submit(note);var job=work.claim();assertEquals(id,job.id());work.complete(job,pipeline.run(job));
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,id));return id;
    }
    UUID latestJob(UUID note) { return jdbc.queryForObject("select id from analysis_job where user_id=? and note_id=? order by created_at desc,id desc limit 1",UUID.class,userId,note); }
    /** 합성 AI가 받은 요청 수(readiness 확인은 세지 않는다). */
    int aiCalls() { return server.requests.size(); }
    Set<UUID> jobIds() { return new HashSet<>(jdbc.queryForList("select id from analysis_job where user_id=?",UUID.class,userId)); }
    Set<UUID> retractedJobs() { return new HashSet<>(jdbc.queryForList("select id from analysis_job where user_id=? and retracted_at is not null",UUID.class,userId)); }
    List<UUID> queuedNotes() { return jdbc.queryForList("select note_id from analysis_job where user_id=? and lifecycle_state in ('queued','running') order by note_id",UUID.class,userId); }
    /** V37의 UPDATE 문(소급). 주석 줄을 빼고 문장 끝 ';'로 나눈다. */
    List<String> migrationUpdates() throws Exception {
        String sql;try(var in=new ClassPathResource("db/migration/V37__retracted_analysis.sql").getInputStream()) { sql=new String(in.readAllBytes(),StandardCharsets.UTF_8); }
        var lines=sql.lines().filter(line->!line.stripLeading().startsWith("--")).toList();
        var out=new ArrayList<String>();for(String statement:String.join("\n",lines).split(";")) if(statement.strip().startsWith("UPDATE")) out.add(statement.strip());
        assertEquals(1,out.size(),"V37의 소급 UPDATE는 작업 하나다");
        return out;
    }

    // ---- 보이는 조회 ----

    /**
     * 사용자가 보는 조회 전부를 HTTP로 읽는다. 키는 조회 이름, 값은 응답 JSON이다.
     * 노트별 조회는 지금 살아 있는 A·B만 읽는다(N은 지운 뒤 404).
     */
    Map<String,JsonNode> capture() throws Exception {
        var out=galaxy();
        out.put("notes",get("/api/notes"));
        out.put("topics",get("/api/topics"));
        out.put("pageGraph",get("/api/graph?scope=all"));
        out.put("graphV2",get("/api/graph/bridges"));
        out.put("recommendations",get("/api/recommendations"));
        out.put("candidates",get("/api/candidates"));
        out.put("reviews",get("/api/reviews"));
        for(UUID note:List.of(a,b)) {
            out.put("note:"+note,get("/api/notes/"+note));
            out.put("noteGraph:"+note,itemsById(get("/api/notes/"+note+"/graph")));
            JsonNode analysis=get("/api/notes/"+note+"/analysis");out.put("analysis:"+note,analysis);
            // 노트의 추천 카드 묶음은 그 노트의 최근 분석 작업을 추천 작업으로 읽은 것이다(화면이 쓰는 경로).
            JsonNode job=analysis.path("job");
            out.put("deck:"+note,job.isObject()?get("/api/recommendation-jobs/"+job.path("id").asString()):mapper.nullNode());
        }
        // 지우는 값은 없다. 노트별 조회의 작업 id·시각은 N 이전과 같은 작업 행이어야 하고, 응답에 그래프 revision 같은 증가 값은 나오지 않는다.
        return out;
    }
    /**
     * 노트 그래프의 개념·관계를 id 순으로 둔다. 응답은 그래프 항목 id 순(AnalysisGraphRepository.items의 order by g.id)인데,
     * 항목 id는 작업 id를 넣어 만든다(GraphAnalysisPipeline.item). A·B의 그래프가 N 이전 작업에서 N의 작업으로 옮겨 가면 순서만 바뀌므로 순서만 맞춘다.
     * 개념·관계의 id와 내용은 그대로 비교한다.
     */
    JsonNode itemsById(JsonNode graph) {
        ObjectNode out=(ObjectNode)graph.deepCopy();
        for(String field:List.of("concepts","relations")) {
            if(!out.path(field).isArray()) continue;
            var rows=new ArrayList<JsonNode>();out.path(field).forEach(rows::add);
            rows.sort(java.util.Comparator.comparing((JsonNode row)->row.path("id").asString()).thenComparing(JsonNode::toString));
            ArrayNode sorted=out.putArray(field);rows.forEach(sorted::add);
        }
        return out;
    }
    /** 주제 그래프(Galaxy)와 키워드 검색. */
    Map<String,JsonNode> galaxy() throws Exception {
        var out=new LinkedHashMap<String,JsonNode>();
        out.put("galaxy",get("/api/graph/topics"));
        out.put("galaxy:"+algorithms,get("/api/graph/topics/"+algorithms));
        out.put("galaxy:"+structures,get("/api/graph/topics/"+structures));
        out.put("galaxy:none",get("/api/graph/topics/none"));
        for(String q:server.keywords) out.put("search:"+q,get("/api/graph/search?q="+URLEncoder.encode(q,StandardCharsets.UTF_8)));
        return out;
    }
    JsonNode get(String path) throws Exception {
        var result=call("GET",path,null).andReturn().getResponse();
        assertEquals(200,result.getStatus(),path+" "+result.getContentAsString());
        return mapper.readTree(result.getContentAsString());
    }
    /** 주제 그래프 응답의 키워드 이름. */
    static Set<String> labels(JsonNode galaxy) {
        var out=new HashSet<String>();
        galaxy.findValues("label").forEach(v->out.add(v.asString()));
        return out;
    }
    /** 노트 몇 개가 보는 조회만 남긴다. */
    static Map<String,JsonNode> only(Map<String,JsonNode> reads,UUID... notes) {
        var out=new LinkedHashMap<String,JsonNode>();
        for(UUID note:notes) reads.forEach((key,value)->{ if(key.endsWith(":"+note)) out.put(key,value); });
        if(out.isEmpty()) throw new AssertionError("노트 조회가 없다");return out;
    }
    /**
     * 답만 더한 그래프 v2: 연결(bridges)과 답한 연결의 수(주제별 cross·internal·confused, summary의 답 수)는 답한 직후 값,
     * 노트 수와 답 대기(pending·pendingNotes·summary.pending)는 N 이전 값이다.
     */
    JsonNode graphV2WithAnswers(JsonNode before,JsonNode answered) {
        ObjectNode expected=(ObjectNode)before.deepCopy();
        expected.set("bridges",answered.path("bridges").deepCopy());
        ArrayNode topics=(ArrayNode)expected.path("topics");
        for(int i=0;i<topics.size();i++) {
            ObjectNode topic=(ObjectNode)topics.get(i);JsonNode source=answered.path("topics").valueStream().filter(t->t.path("id").equals(topic.path("id"))).findFirst().orElseThrow();
            for(String field:List.of("crossCount","internalCount","confusedCount")) topic.set(field,source.path(field));
        }
        ObjectNode unassigned=(ObjectNode)expected.path("unassigned");for(String field:List.of("crossCount","internalCount","confusedCount")) unassigned.set(field,answered.path("unassigned").path(field));
        ObjectNode summary=(ObjectNode)expected.path("summary");for(String field:List.of("understood","confused","known","evidenceLost")) summary.set(field,answered.path("summary").path(field));
        return expected;
    }
    /** 답한 직후 발견 목록 answered에서 N 이전 목록 before에 있던 것과 답한(reviewStatus가 unreviewed가 아닌) 주장만 남긴다(순서는 answered 그대로). */
    static JsonNode candidatesWithAnswers(JsonNode before,JsonNode answered) {
        var keep=new HashSet<String>();before.path("results").forEach(r->keep.add(r.path("id").asString()));
        ObjectNode expected=(ObjectNode)answered.deepCopy();ArrayNode results=expected.putArray("results");
        answered.path("results").forEach(r->{ if(keep.contains(r.path("id").asString()) || !r.path("reviewStatus").asString().equals("unreviewed")) results.add(r.deepCopy()); });
        return expected;
    }
    /** 조회마다 JSON이 같아야 한다. 다른 조회를 모두 모아 한 번에 알린다. */
    static void assertSameReads(Map<String,JsonNode> expected,Map<String,JsonNode> actual) {
        assertEquals(expected.keySet(),actual.keySet());
        var checks=new ArrayList<Executable>();
        for(String key:expected.keySet()) {
            String x=expected.get(key).toPrettyString(),y=actual.get(key).toPrettyString();
            checks.add(()->{ if(!x.equals(y)) fail(key+" 다름\n기대: "+x+"\n실제(N 삭제 뒤): "+y); });
        }
        assertAll("N을 지운 뒤 조회가 기대와 같다",checks);
    }
}
