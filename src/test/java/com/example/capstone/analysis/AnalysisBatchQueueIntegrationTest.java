package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 일괄 접수가 만든 작업(batch)의 순서·마감·비교 묶음과, 노트 하나를 요청한 작업(single)의 순서·마감이 그대로인지(#216, docs #63).
 * 방식은 E1 실험 패치를 옮긴 것이다. 계정의 기다리는 일괄 작업은 5개로 작게 잡았다.
 */
@SpringBootTest(properties = {"capstone.ai.enabled=true", "capstone.ai.pipeline.synthetic-stub=true", "capstone.ai.execution.worker-enabled=false",
        "capstone.ai.execution.poll-ms=3600000", "capstone.ai.batch.max-waiting=5"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalysisBatchQueueIntegrationTest extends ApiIntegrationSupport {
    static final Path policy = policy();
    static Path policy() {
        try {
            Path path = Files.createTempFile("batch-policy-", ".json");
            Files.writeString(path, SyntheticPipelineServer.POLICY);
            return path;
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    @DynamicPropertySource static void config(DynamicPropertyRegistry registry) { registry.add("capstone.ai.pipeline.policy-file", policy::toString); }
    @AfterAll static void cleanupPolicy() throws Exception { Files.delete(policy); }
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    @Autowired AnalysisWorkService work;
    static final PipelineOutput EMPTY = new PipelineOutput(List.of(), List.of(), List.of());

    // 선점은 모든 사용자의 대기열에서 고르므로 앞 테스트의 대기 작업을 끝낸다.
    @BeforeEach void isolate() {
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',lease_token=null,lease_until=null where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
    }

    @Test void 단건_요청은_접수_순서대로이고_마감은_접수부터_900초다() throws Exception {
        UUID a = note("a", null, "가"), b = note("b", null, "나");
        JsonNode first = work.submit(userId, a), second = work.submit(userId, b);
        assertEquals("single", queueClass(id(first)));
        assertTrue(jdbc.queryForObject("select deadline-created_at between interval '899 seconds' and interval '901 seconds' from analysis_job where id=?", Boolean.class, id(first)));
        Work claimed = work.claim();
        assertEquals(a, claimed.noteId());
        // 단건 작업의 마감은 선점해도 바뀌지 않는다.
        assertEquals(deadline(id(first)), claimed.deadline());
        assertEquals(b, work.claim().noteId());
        assertEquals(id(second), job(b));
    }

    @Test void 단건_요청은_먼저_접수된_일괄_작업보다_먼저다() throws Exception {
        UUID x = note("x", null, "가"), y = note("y", null, "나"), z = note("z", null, "다");
        assertEquals(2, work.submitBatch(userId, List.of(x, y), null));
        JsonNode single = work.submit(userId, z);
        Work first = work.claim();
        assertEquals(z, first.noteId());
        assertEquals(id(single), first.id());
        assertEquals(deadline(first.id()), first.deadline());
    }

    @Test void 일괄_작업은_기다린_시간이_마감에_들지_않아_대기_중_시간_초과로_끝나지_않는다() throws Exception {
        UUID a = note("a", null, "가");
        work.submitBatch(userId, List.of(a), null);
        UUID job = job(a);
        assertEquals(0, snapshots(job));
        // 접수 뒤 900초가 넘게 기다렸다.
        jdbc.update("update analysis_job set created_at=clock_timestamp()-interval '2000 seconds' where id=?", job);
        work.expire();
        assertEquals("queued", state(job));
        Work claimed = work.claim();
        assertEquals(job, claimed.id());
        assertTrue(claimed.deadline().isAfter(Instant.now().plusSeconds(800)));
        assertTrue(claimed.deadline().isBefore(Instant.now().plusSeconds(901)));
        work.complete(claimed, EMPTY);
        assertEquals("succeeded", state(job));
        assertNull(jdbc.queryForObject("select failure_code from analysis_job where id=?", String.class, job));
    }

    @Test void 접수하고_24시간_안에_시작하지_못하면_시간_초과다() throws Exception {
        UUID a = note("a", null, "가");
        work.submitBatch(userId, List.of(a), null);
        UUID job = job(a);
        assertTrue(jdbc.queryForObject("select deadline-created_at between interval '23 hours 59 minutes' and interval '24 hours 1 minute' from analysis_job where id=?", Boolean.class, job));
        jdbc.update("update analysis_job set deadline=clock_timestamp()-interval '1 second' where id=?", job);
        work.expire();
        assertEquals("failed", state(job));
        assertEquals("TIMEOUT", jdbc.queryForObject("select failure_code from analysis_job where id=?", String.class, job));
    }

    @Test void 일괄_작업은_다른_주제를_먼저_하고_주제를_번갈아_최근에_고친_노트부터_한다() throws Exception {
        UUID ta = topic("A"), tb = topic("B");
        UUID a1 = note("a1", ta, "가"), a2 = note("a2", ta, "나"), a3 = note("a3", ta, "다"), b1 = note("b1", tb, "라"), b2 = note("b2", tb, "마");
        work.submit(userId, a1);
        work.complete(work.claim(), EMPTY);
        work.submitBatch(userId, List.of(a2, a3, b1, b2), null);
        Work first = work.claim(); assertEquals(b2, first.noteId());   // 다른 주제(A)에 분석된 노트가 있는 B 가운데 가장 최근에 고친 노트
        work.complete(first, EMPTY);
        Work second = work.claim(); assertEquals(a3, second.noteId()); // A와 B가 하나씩이므로 마지막 분석이 오래전인 A의 최근 노트
        work.complete(second, EMPTY);
        Work third = work.claim(); assertEquals(b1, third.noteId());   // A 2개, B 1개 → B
        work.complete(third, EMPTY);
        assertEquals(a2, work.claim().noteId());
    }

    @Test void 연결된_노트는_바깥_파일의_수정_시각으로_최근을_가린다() throws Exception {
        UUID older = note("나중에 저장했지만 오래된 파일", null, "가"), newer = note("먼저 저장한 최근 파일", null, "나");
        UUID link = UUID.randomUUID();
        jdbc.update("insert into note_link(id,user_id,kind,name) values(?,?,'folder','연결')", link, userId);
        jdbc.update("update note set source='folder',link_id=?,external_path=title||'.md',external_sha256=repeat('a',64),external_modified_at=?::timestamptz where id=?",
                link, "2020-01-01T00:00:00Z", older);
        jdbc.update("update note set source='folder',link_id=?,external_path=title||'.md',external_sha256=repeat('b',64),external_modified_at=?::timestamptz where id=?",
                link, "2026-01-01T00:00:00Z", newer);
        jdbc.update("update note set updated_at=clock_timestamp() where id=?", older);
        work.submitBatch(userId, List.of(older, newer), null);
        assertEquals(newer, work.claim().noteId());
    }

    @Test void 일괄_작업은_시작할_때_묶음을_만들어_기다리는_동안_고쳐도_대체되지_않는다() throws Exception {
        UUID a = note("a", null, "가"), b = note("b", null, "나");
        work.submitBatch(userId, List.of(a), null);
        UUID job = job(a);
        put(a, "고친 가", 0);
        put(b, "고친 나", 0);
        assertEquals("queued", state(job));
        Work claimed = work.claim();
        assertEquals(job, claimed.id());
        assertTrue(work.current(claimed));
        JsonNode primary = claimed.documents().stream().filter(d -> d.path("noteId").asString().equals(a.toString())).findFirst().orElseThrow();
        assertEquals("고친 가", primary.path("body").asString());
        assertEquals(1, jdbc.queryForObject("select note_version from analysis_job where id=?", Integer.class, job));
        assertTrue(claimed.documents().stream().anyMatch(d -> d.path("body").asString().equals("고친 나")));
        work.complete(claimed, EMPTY);
        assertEquals("succeeded", state(job));
    }

    @Test void 기다리는_동안_분석_한도를_넘게_고친_노트는_시작하지_않고_끝낸다() throws Exception {
        UUID a = note("a", null, "가");
        work.submitBatch(userId, List.of(a), null);
        UUID job = job(a);
        put(a, "a".repeat(50_001), 0);
        assertNull(work.claim());
        assertEquals("cancelled", state(job));
        assertEquals(0, snapshots(job));
    }

    @Test void 일괄_작업의_묶음은_최근에_분석된_노트를_최근에_고친_노트보다_먼저_담는다() throws Exception {
        UUID analyzed = note("먼저 분석된 노트", null, "가");
        List<UUID> later = new ArrayList<>();
        for (int i = 0; i < 21; i++) later.add(note("n" + i, null, "내용" + i));
        work.submit(userId, analyzed);
        work.complete(work.claim(), EMPTY);
        UUID target = later.getLast();
        work.submitBatch(userId, List.of(target), null);
        Work claimed = work.claim();
        assertEquals(target, claimed.noteId());
        assertEquals(20, claimed.documents().size());
        assertTrue(claimed.documents().stream().anyMatch(d -> d.path("noteId").asString().equals(analyzed.toString())));
    }

    @Test void 기다리던_일괄_작업의_노트를_직접_요청하면_단건으로_올린다() throws Exception {
        UUID a = note("a", null, "가"), b = note("b", null, "나");
        work.submitBatch(userId, List.of(a, b), null);
        UUID queued = job(b);
        JsonNode promoted = work.submit(userId, b);
        assertEquals(queued, id(promoted));
        assertEquals("single", queueClass(queued));
        assertTrue(jdbc.queryForObject("select deadline<=clock_timestamp()+interval '900 seconds' from analysis_job where id=?", Boolean.class, queued));
        assertEquals(b, work.claim().noteId());
        assertEquals(a, work.claim().noteId());
    }

    @Test void 일괄_접수는_대기_진행_중이거나_이미_분석된_노트와_분석할_수_없는_노트를_넘긴다() throws Exception {
        UUID active = note("active", null, "가"), done = note("done", null, "나"), blank = note("blank", null, "  \n "),
                huge = note("huge", null, "a".repeat(50_001)), fresh = note("fresh", null, "라");
        work.submit(userId, done);
        work.complete(work.claim(), EMPTY);
        JsonNode single = work.submit(userId, active);
        assertEquals(1, work.submitBatch(userId, null, null));
        assertEquals("batch", queueClass(job(fresh)));
        assertEquals(id(single), job(active));
        assertEquals("single", queueClass(job(active)));
        assertNull(activeJob(blank));
        assertNull(activeJob(huge));
        assertNull(activeJob(done));
        // 다시 보내도 같은 노트가 두 번 들어가지 않는다.
        assertEquals(0, work.submitBatch(userId, List.of(fresh, active), null));
        // 다른 사용자의 노트는 건드리지 않는다.
        assertEquals(0, jdbc.queryForObject("select count(*) from analysis_job where user_id=?", Integer.class, otherId));
        // 실패한 노트는 다시 접수하면 대상이 된다.
        jdbc.update("update analysis_job set status='failed',lifecycle_state='failed',failure_code='TIMEOUT' where note_id=?", fresh);
        assertEquals(1, work.submitBatch(userId, List.of(fresh), null));
        assertNotNull(activeJob(fresh));
        assertFalse(jdbc.queryForObject("select analysis_rerequested from note where id=?", Boolean.class, fresh));
    }

    @Test void 계정의_기다리는_일괄_작업은_한도까지만_만들고_최근에_고친_노트부터_접수한다() throws Exception {
        List<UUID> notes = new ArrayList<>();
        for (int i = 0; i < 7; i++) notes.add(note("n" + i, null, "내용 " + i));
        // noteIds를 생략하면 분석되지 않은 노트 전부가 대상이지만 기다리는 일괄 작업은 5개까지다.
        assertEquals(5, work.submitBatch(userId, null, null));
        assertNull(activeJob(notes.get(0)));
        assertNull(activeJob(notes.get(1)));
        for (UUID note : notes.subList(2, 7)) assertEquals("batch", queueClass(job(note)));
        // 자리가 없으면 다시 보내도 0이다. 오류가 아니다.
        assertEquals(0, work.submitBatch(userId, null, null));
        assertEquals(0, work.submitBatch(userId, List.of(notes.get(0)), null));
        // 하나가 끝나 자리가 나면 그만큼 더 받는다.
        work.complete(work.claim(), EMPTY);
        assertEquals(1, work.submitBatch(userId, null, null));
        assertEquals(5, jdbc.queryForObject("select count(*) from analysis_job where user_id=? and queue_class='batch' and lifecycle_state in ('queued','running')", Integer.class, userId));
        // 노트 하나를 요청하는 단건은 이 한도를 보지 않는다.
        assertNotNull(work.submit(userId, notes.get(0)));
        // 다른 계정의 자리는 따로 센다.
        assertEquals(1, work.submitBatch(otherId, List.of(foreignNote("남의 노트")), null));
    }

    @Test void 일괄_작업은_계정마다_차례를_돌려_먼저_많이_접수한_계정이_다른_계정을_밀어내지_않는다() throws Exception {
        List<UUID> mine = new ArrayList<>();
        // 노트를 주제 하나에 하나씩 두어 순서 기준에서 늘 앞서게 한다.
        for (int i = 0; i < 4; i++) mine.add(note("m" + i, topic("과목 " + i), "내용 " + i));
        assertEquals(4, work.submitBatch(userId, mine, null));
        List<UUID> theirs = List.of(foreignNote("o0"), foreignNote("o1"));
        assertEquals(2, work.submitBatch(otherId, theirs, null));
        List<UUID> owners = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Work claimed = work.claim();
            owners.add(claimed.userId());
            work.complete(claimed, EMPTY);
        }
        // 먼저 기다린 계정부터, 그다음은 마지막으로 일괄 작업을 시작한 때가 오래된 계정 차례다.
        assertEquals(List.of(userId, otherId, userId, otherId, userId, userId), owners);
    }

    @Test void 대기열과_노트가_많아도_일괄_작업_선점은_대기_작업마다_노트_전체를_다시_세지_않는다() throws Exception {
        // 계정 하나에 노트 3,000개(반은 분석됨)와 기다리는 일괄 작업 1,500개를 직접 넣는다(접수 한도를 넘는 양을 흉내 낸다).
        jdbc.update("""
                insert into note(id,user_id,topic_id,title,body,version,input_revision,created_at,updated_at)
                select gen_random_uuid(),?,null,'대량 '||g,'본문 '||g,0,0,now(),now()-g*interval '1 second' from generate_series(1,3000) g""", userId);
        jdbc.update("""
                insert into analysis_job(id,user_id,note_id,note_version,status,extractor,lifecycle_state,input_revision,finished_at,queue_class)
                select gen_random_uuid(),user_id,id,0,'succeeded','fixture','succeeded',0,now(),'batch' from note
                where user_id=? and title like '대량 %' and substring(title from 4)::int % 2 = 0""", userId);
        jdbc.update("""
                insert into analysis_job(id,user_id,note_id,note_version,status,extractor,lifecycle_state,input_revision,deadline,contract_revision,runtime_epoch,queue_class)
                select gen_random_uuid(),user_id,id,0,'pending','ai-integration-2026-10-30-adopted.1','queued',0,now()+interval '1 day',
                 'ai-integration-2026-10-30-adopted.1',(select epoch from analysis_runtime_fence where singleton),'batch' from note
                where user_id=? and title like '대량 %' and substring(title from 4)::int % 2 = 1""", userId);
        jdbc.execute("analyze");
        long started = System.nanoTime();
        Work claimed = work.claim();
        long millis = (System.nanoTime() - started) / 1_000_000;
        assertNotNull(claimed);
        assertEquals(userId, claimed.userId());
        // 대기 작업마다 노트 전체를 세면 대기 수 x 노트 수로 늘어 이 상한을 크게 넘는다. 넉넉한 상한으로 곱으로 늘지 않음만 본다.
        assertTrue(millis < 2_000, "batch claim took " + millis + "ms");
        // 모든 노트가 미분류라 순서 기준 1~3은 같고, 가장 최근에 고친 대기 노트(대량 1)를 먼저 고른다.
        assertEquals("대량 1", jdbc.queryForObject("select title from note where id=?", String.class, claimed.noteId()));
    }

    private UUID foreignNote(String title) throws Exception {
        return UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(Map.of("title", title, "body", "본문 " + title)), otherBearer)
                .andExpect(status().isCreated())).path("id").asString());
    }

    private void put(UUID note, String body, int version) throws Exception {
        call("PUT", "/api/notes/" + note, mapper.writeValueAsString(Map.of("title", jdbc.queryForObject("select title from note where id=?", String.class, note),
                "body", body, "version", version))).andExpect(status().isOk());
    }
    private static UUID id(JsonNode job) { return UUID.fromString(job.path("id").asString()); }
    private UUID job(UUID note) { return activeJob(note); }
    private UUID activeJob(UUID note) {
        List<UUID> ids = jdbc.queryForList("select id from analysis_job where note_id=? and status in ('pending','running')", UUID.class, note);
        return ids.isEmpty() ? null : ids.getFirst();
    }
    private Instant deadline(UUID job) { return jdbc.queryForObject("select deadline from analysis_job where id=?", java.sql.Timestamp.class, job).toInstant(); }
    private String state(UUID job) { return jdbc.queryForObject("select lifecycle_state from analysis_job where id=?", String.class, job); }
    private String queueClass(UUID job) { return jdbc.queryForObject("select queue_class from analysis_job where id=?", String.class, job); }
    private int snapshots(UUID job) { return jdbc.queryForObject("select count(*) from analysis_snapshot where job_id=?", Integer.class, job); }
}
