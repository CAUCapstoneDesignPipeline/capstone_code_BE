package com.example.capstone.link;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 폴더 연결(#216)과 삭제·내보내기·탈퇴(#217)가 맞물리는 자리. 노트는 SQL로 꾸미지 않고 실제 동기화 API로 들인다.
 * 동기화로 들어온 노트의 삭제·연결 끊기, 내보내기의 includeLinked, 일괄 분석 작업이 남은 계정의 탈퇴를 본다. 지어낸 파일만 쓴다.
 */
@SpringBootTest(properties={"capstone.ai.execution.readiness-cache=0s","capstone.ai.enabled=true","capstone.ai.execution.budget-microunits=1000",
        "capstone.ai.execution.currency=KRW","capstone.ai.execution.required-profiles=fixture","capstone.ai.execution.worker-enabled=false"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(FolderLinkLifecycleIntegrationTest.PipelineConfig.class)
class FolderLinkLifecycleIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server=server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only",2097152); } catch(Exception e) { throw new IllegalStateException(e); } }
    static final AtomicReference<Function<Work,PipelineOutput>> action=new AtomicReference<>();
    @TestConfiguration static class PipelineConfig { @Bean @Primary AnalysisPipeline pipeline() { return work->action.get().apply(work); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url",()->server.baseUri().toString());p.add("capstone.ai.client.service-token",()->"synthetic-token-only");
    }
    @Autowired AnalysisWorker worker;

    @BeforeEach void flags() {
        jdbc.update("update feature_flag set enabled=true, audience='all' where key in ('folder_link','graph_v2')");
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='connections_home'");
    }

    @Test void 동기화로_들어온_노트는_근거로_쓰였어도_지워지고_다음_동기화에서_본문을_다시_받는다() throws Exception {
        UUID link=link("학교 노트",bearer);
        UUID sync=start(link,bearer);
        JsonNode sent=send(link,sync,List.of(file("운영체제/스케줄링.md","s1","선점형 스케줄러는 실행 중인 작업을 멈출 수 있다."),
                file("운영체제/교착 상태.md","d1","교착 상태는 서로의 자원을 기다리며 멈춘 상태다.")),bearer);
        call("POST",finish(link,sync),null).andExpect(status().isOk());
        UUID scheduling=noteId(sent,0),deadlock=noteId(sent,1);
        UUID own=note("직접 쓴 노트",null,"문맥 교환은 실행 중인 작업을 바꾸는 일이다.");

        // 연결된 노트도 분석 요청과 답하기는 된다
        action.set(w->output(result(w,List.of(scheduling,own),"연결된 노트를 근거로 한 결론")));
        UUID job=analyze(scheduling);
        answer(job);
        call("PUT","/api/notes/"+scheduling,"{\"title\":\"스케줄링\",\"body\":\"고친 본문\",\"version\":0}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOTE_READ_ONLY"));

        call("DELETE","/api/notes/"+scheduling,null).andExpect(status().isNoContent());
        call("GET","/api/notes/"+scheduling,null).andExpect(status().isNotFound());
        call("GET","/api/notes/"+deadlock,null).andExpect(status().isOk()).andExpect(jsonPath("$.readOnly").value(true));
        assertThat(json(call("GET","/api/graph/bridges",null).andExpect(status().isOk())).path("summary").path("evidenceLost").asInt()).isEqualTo(1);
        assertThat(count("select count(*) from analysis_job where id=?",job)).isEqualTo(1);
        assertThat(json(call("GET","/api/note-links",null)).path("links").get(0).path("noteCount").asInt()).isEqualTo(1);

        // 지운 노트의 파일이 폴더에 그대로 있으면 다음 동기화는 그 파일을 새 파일로 보고 본문을 요청한다
        UUID again=start(link,bearer);
        JsonNode manifest=send(link,again,List.of(manifest("운영체제/스케줄링.md","s1"),manifest("운영체제/교착 상태.md","d1")),bearer);
        assertThat(statuses(manifest)).containsExactly("needs_body","unchanged");
        JsonNode body=send(link,again,List.of(file("운영체제/스케줄링.md","s1","선점형 스케줄러는 실행 중인 작업을 멈출 수 있다.")),bearer);
        assertThat(statuses(body)).containsExactly("created");
        assertThat(noteId(body,0)).isNotEqualTo(scheduling);
        call("POST",finish(link,again),null).andExpect(status().isOk());
        // 예전 결과의 근거 소실은 다시 들인 노트로 되살아나지 않는다
        assertThat(json(call("GET","/api/graph/bridges",null)).path("summary").path("evidenceLost").asInt()).isEqualTo(1);
    }

    @Test void 내보내기는_동기화한_노트를_includeLinked일_때만_넣고_연결을_끊고_남긴_노트도_그렇다() throws Exception {
        UUID network=topic("네트워크");
        note("직접 쓴 노트",network,"직접 쓴 본문");
        UUID kept=link("남길 폴더",bearer),dropped=link("지울 폴더",bearer);
        UUID sync=start(kept,bearer);
        send(kept,sync,List.of(file("네트워크/TCP/혼잡 제어.md","c1","혼잡 창을 줄인다."),file("메모.md","m1","미분류 메모")),bearer);
        call("POST",finish(kept,sync),null).andExpect(status().isOk());
        UUID other=start(dropped,bearer);
        send(dropped,other,List.of(file("지울 과목/노트.md","x1","지울 노트의 본문")),bearer);
        call("POST",finish(dropped,other),null).andExpect(status().isOk());

        assertThat(unzip("")).containsOnlyKeys("네트워크/직접 쓴 노트.md");
        Map<String,String> linked=unzip("?includeLinked=true");
        assertThat(linked).containsOnlyKeys("메모.md","네트워크/직접 쓴 노트.md","네트워크/TCP/혼잡 제어.md","지울 과목/노트.md");
        assertThat(linked.get("네트워크/TCP/혼잡 제어.md")).isEqualTo("혼잡 창을 줄인다.");
        assertThat(linked.keySet().iterator().next()).isEqualTo("메모.md");

        call("DELETE","/api/note-links/"+kept+"?notes=keep",null).andExpect(status().isNoContent());
        call("DELETE","/api/note-links/"+dropped+"?notes=delete",null).andExpect(status().isNoContent());
        // 끊고 남긴 노트는 출처가 여전히 폴더라 기본 내보내기에서 빠지고 includeLinked면 들어간다. 지운 연결의 노트는 어디에도 없다
        assertThat(unzip("")).containsOnlyKeys("네트워크/직접 쓴 노트.md");
        assertThat(unzip("?includeLinked=true")).containsOnlyKeys("메모.md","네트워크/직접 쓴 노트.md","네트워크/TCP/혼잡 제어.md");
        // 동기화가 만든 주제는 연결을 끊어도 남는다
        assertThat(count("select count(*) from topic where user_id=? and name='지울 과목'",userId)).isEqualTo(1);
        // 다른 사용자의 내보내기에는 아무것도 없다
        assertThat(unzip("?includeLinked=true",otherBearer)).isEmpty();
    }

    @Test void 연결을_끊어_노트를_지우면_기다리던_일괄_작업도_끝나고_남긴_노트는_읽기_전용으로_분석을_기다린다() throws Exception {
        UUID dropped=link("지울 폴더",bearer),kept=link("남길 폴더",bearer);
        UUID first=start(dropped,bearer);
        JsonNode gone=send(dropped,first,List.of(file("a.md","a1","지울 첫 노트"),file("b.md","b1","지울 둘째 노트")),bearer);
        call("POST",finish(dropped,first),null).andExpect(status().isOk());
        UUID second=start(kept,bearer);
        UUID survivor=noteId(send(kept,second,List.of(file("c.md","c1","남길 노트")),bearer),0);
        call("POST",finish(kept,second),null).andExpect(status().isOk());

        ready();
        assertThat(json(call("POST","/api/analysis/batch",null).andExpect(status().isAccepted())).path("accepted").asInt()).isEqualTo(3);
        List<UUID> goneIds=List.of(noteId(gone,0),noteId(gone,1));
        List<UUID> goneJobs=jdbc.queryForList("select id from analysis_job where user_id=? and note_id in (?,?)",UUID.class,userId,goneIds.get(0),goneIds.get(1));
        assertThat(goneJobs).hasSize(2);

        call("DELETE","/api/note-links/"+dropped+"?notes=delete",null).andExpect(status().isNoContent());
        for(UUID job:goneJobs) {
            assertThat(jdbc.queryForObject("select status||':'||lifecycle_state from analysis_job where id=?",String.class,job)).isEqualTo("failed:superseded");
        }
        assertThat(jdbc.queryForObject("select queue_class||':'||lifecycle_state from analysis_job where user_id=? and note_id=?",String.class,userId,survivor))
                .isEqualTo("batch:queued");

        call("DELETE","/api/note-links/"+kept+"?notes=keep",null).andExpect(status().isNoContent());
        JsonNode note=json(call("GET","/api/notes/"+survivor,null).andExpect(status().isOk()));
        assertThat(note.path("source").asString()).isEqualTo("folder");
        assertThat(note.has("linkId")).isFalse();
        assertThat(note.path("readOnly").asBoolean()).isTrue();
        call("PUT","/api/notes/"+survivor,"{\"title\":\"c\",\"body\":\"고친 본문\",\"version\":0}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOTE_READ_ONLY"));
        JsonNode progress=json(call("GET","/api/analysis/progress",null).andExpect(status().isOk()));
        assertThat(progress.path("noteCount").asInt()).isEqualTo(1);
        assertThat(progress.path("waitingCount").asInt()).isEqualTo(1);
        assertThat(json(call("GET","/api/note-links",null)).path("links")).isEmpty();
    }

    @Test void 탈퇴는_동기화한_연결과_진행_중_동기화와_일괄_분석_작업까지_지운다() throws Exception {
        UUID link=link("학교 노트",bearer);
        UUID sync=start(link,bearer);
        send(link,sync,List.of(file("운영체제/스케줄링.md","s1","스케줄링 본문"),file("메모.md","m1","메모 본문")),bearer);
        call("POST",finish(link,sync),null).andExpect(status().isOk());
        note("직접 쓴 노트",null,"직접 쓴 본문");
        start(link,bearer); // 끝내지 않은 동기화
        ready();
        assertThat(json(call("POST","/api/analysis/batch",null).andExpect(status().isAccepted())).path("accepted").asInt()).isEqualTo(3);

        // 다른 사용자도 연결과 일괄 작업을 가진다
        UUID theirLink=link("다른 폴더",otherBearer);
        UUID theirSync=start(theirLink,otherBearer);
        send(theirLink,theirSync,List.of(file("남의 노트.md","o1","남의 본문")),otherBearer);
        call("POST",finish(theirLink,theirSync),null,otherBearer).andExpect(status().isOk());
        ready();
        call("POST","/api/analysis/batch",null,otherBearer).andExpect(status().isAccepted());
        String theirs=snapshot(otherId);

        call("POST","/api/account/delete","{\"confirm\":\"계정 삭제\"}").andExpect(status().isNoContent());

        for(String table:List.of("note","note_link","topic","analysis_job")) {
            assertThat(count("select count(*) from "+table+" where user_id=?",userId)).as(table).isZero();
        }
        assertThat(count("select count(*) from app_user where id=?",userId)).isZero();
        call("GET","/api/note-links",null).andExpect(status().isUnauthorized());
        assertThat(snapshot(otherId)).isEqualTo(theirs);
        assertThat(json(call("GET","/api/note-links",null,otherBearer)).path("links")).hasSize(1);
    }

    // ---- 동기화 ----

    private UUID link(String name,String token) throws Exception {
        return UUID.fromString(json(call("POST","/api/note-links",mapper.writeValueAsString(Map.of("kind","folder","name",name)),token)
                .andExpect(status().isCreated())).path("id").asString());
    }
    private UUID start(UUID link,String token) throws Exception {
        return UUID.fromString(json(call("POST","/api/note-links/"+link+"/syncs",null,token).andExpect(status().isCreated())).path("id").asString());
    }
    private JsonNode send(UUID link,UUID sync,List<Map<String,Object>> files,String token) throws Exception {
        JsonNode result=json(call("POST","/api/note-links/"+link+"/syncs/"+sync+"/files",mapper.writeValueAsString(Map.of("files",files)),token)
                .andExpect(status().isOk()));
        assertThat(result.path("results")).hasSize(files.size());
        return result;
    }
    private static String finish(UUID link,UUID sync) { return "/api/note-links/"+link+"/syncs/"+sync+"/finish"; }
    private static Map<String,Object> manifest(String path,String content) {
        Map<String,Object> file=new LinkedHashMap<>();
        file.put("path",path);file.put("modifiedAt","2026-11-20T08:14:00Z");file.put("sha256",AiResponseValidator.hash(content));
        return file;
    }
    private static Map<String,Object> file(String path,String content,String body) {
        Map<String,Object> file=manifest(path,content);file.put("body",body);return file;
    }
    private static UUID noteId(JsonNode result,int index) { return UUID.fromString(result.path("results").get(index).path("noteId").asString()); }
    private static List<String> statuses(JsonNode result) {
        List<String> out=new ArrayList<>();result.path("results").forEach(item->out.add(item.path("status").asString()));return out;
    }

    // ---- 내보내기 ----

    private Map<String,String> unzip(String query) throws Exception { return unzip(query,bearer); }
    private Map<String,String> unzip(String query,String token) throws Exception {
        byte[] bytes=call("GET","/api/account/export"+query,null,token).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        Map<String,String> entries=new LinkedHashMap<>();
        try(ZipInputStream zip=new ZipInputStream(new ByteArrayInputStream(bytes),StandardCharsets.UTF_8)) {
            for(ZipEntry entry=zip.getNextEntry();entry!=null;entry=zip.getNextEntry()) entries.put(entry.getName(),new String(zip.readAllBytes(),StandardCharsets.UTF_8));
        }
        return entries;
    }

    // ---- 분석 ----

    private UUID analyze(UUID note) throws Exception {
        ready();
        UUID job=UUID.fromString(json(call("POST","/api/notes/"+note+"/recommendation-jobs",null).andExpect(status().isAccepted())).path("id").asString());
        ready();assertThat(worker.runOne()).isTrue();
        return job;
    }
    private void answer(UUID job) throws Exception {
        String card=json(call("GET","/api/recommendation-jobs/"+job,null).andExpect(status().isOk())).path("recommendations").get(0).path("id").asString();
        call("POST","/api/recommendations/"+card+"/feedback","{\"action\":\"understood\"}").andExpect(status().isNoContent());
    }
    private void ready() { server.enqueue(new ScriptedAiServer.Reply(200,"{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"fixture\"]}",Map.of())); }
    private static PipelineOutput output(ObjectNode... results) { return new PipelineOutput(List.of(),List.of(),List.of(results)); }
    private ObjectNode result(Work job,List<UUID> notes,String conclusion) {
        ObjectNode r=mapper.createObjectNode();UUID id=UUID.randomUUID();r.put("id",id.toString());r.put("ref",id.toString());r.put("identitySha256",AiResponseValidator.hash(id.toString()));r.put("kind","graph");r.put("conclusion",conclusion);r.putArray("conditions");r.putArray("trace");
        ObjectNode detail=r.putObject("detail");detail.put("hypothesis",false);var concepts=detail.putObject("path").putArray("concepts");
        for(String label:List.of("스케줄링","문맥 교환")) concepts.addObject().put("conceptId",UUID.randomUUID().toString()).put("label",label);
        r.put("derivationStatus","conclusion");r.put("soundness","sound");r.putArray("dependsOn");
        var novelty=r.putArray("noveltyNoteIds");var evidence=r.putArray("evidence");
        for(UUID note:notes) {
            JsonNode doc=job.documents().stream().filter(d->d.path("noteId").asString().equals(note.toString())).findFirst().orElseThrow();
            novelty.add(note.toString());var e=evidence.addObject();e.set("snapshotId",doc.path("snapshotId"));e.put("claimRef","c"+notes.indexOf(note));e.put("startOffset",0);e.put("endOffset",doc.path("body").asString().length());e.put("quote",doc.path("body").asString());
        }
        return r;
    }

    // ---- 비교 ----

    private int count(String sql,Object... arguments) { return jdbc.queryForObject(sql,Integer.class,arguments); }
    /** 사용자의 노트·연결·주제·분석 작업 행을 표마다 "수:내용 해시"로 모은다. */
    private String snapshot(UUID user) {
        StringBuilder out=new StringBuilder();
        for(String table:List.of("note","note_link","topic","analysis_job"))
            out.append(table).append('=').append(jdbc.queryForObject("select count(*)||':'||coalesce(md5(string_agg(x::text,'|' order by x::text)),'') from "+table+" x where x.user_id=?",String.class,user)).append(';');
        return out.toString();
    }
}
