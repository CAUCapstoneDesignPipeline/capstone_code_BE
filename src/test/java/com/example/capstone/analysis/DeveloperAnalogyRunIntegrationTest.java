package com.example.capstone.analysis;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 개발자 대시보드의 비슷한 개념 추천 실행 기록(#207, docs #55). 실행 기록 행과 카드는 SQL·저장소로 직접 넣는다.
 * 기록이 없는 작업의 응답이 그대로인지, 기존 집계가 비슷한 개념 결과를 세지 않는지, 초기화가 새 표를 비우는지 본다.
 */
@SpringBootTest(properties = {"capstone.ai.enabled=true", "capstone.ai.execution.worker-enabled=false",
        "capstone.ai.execution.poll-ms=3600000", "capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class DeveloperAnalogyRunIntegrationTest extends ApiIntegrationSupport {
    private static final String LIST = "/api/developer/analysis-jobs";
    private static final String A_BODY = "여러 노드가 버스 하나를 함께 쓴다. 프레임 길이를 제한하고 충돌하면 다시 보낸다.";
    private static final String B_BODY = "먼저 온 프로세스가 끝날 때까지 CPU를 쓴다. 시간 할당량이 끝나면 다음 프로세스에 넘긴다.";
    private static final List<String> TABLES = List.of("analysis_analogy", "analysis_analogy_item", "analysis_analogy_run", "analogy_memo");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired AnalysisWorkService work;
    @Autowired AnalogyResultRepository analogyResults;
    @Autowired TransactionTemplate tx;
    String developer;

    @BeforeEach
    void developer() {
        developer = tokens.issue(users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now())).getId());
    }

    @Test
    void 실행_기록이_없는_작업의_응답은_analogy_필드_없이_기록이_생겼다_지워져도_글자까지_같다() throws Exception {
        UUID job = job(note("기록 없음-" + UUID.randomUUID(), null, A_BODY), false);
        String before = call("GET", LIST + "/" + job, null, developer).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(before.contains("analogy"));
        assertEquals(List.of("id", "user", "noteId", "noteTitle", "noteVersion", "status", "lifecycleState", "failureCode", "attempt", "createdAt",
                "retractedAt", "startedAt", "finishedAt", "durationMs", "extractor", "deadline", "stages", "inputs", "results"), names(mapper.readTree(before)));

        run(job, "completed", null, 3, 40, 2, 2, 1200L, 90L);
        String during = call("GET", LIST + "/" + job, null, developer).andReturn().getResponse().getContentAsString();
        assertNotEquals(before, during);
        jdbc.update("delete from analysis_analogy_run where job_id=?", job);
        assertEquals(before, call("GET", LIST + "/" + job, null, developer).andReturn().getResponse().getContentAsString());
    }

    @Test
    void 네_가지_끝난_모양과_토큰_NULL을_계약대로_준다() throws Exception {
        UUID completed = job(note("완료-" + UUID.randomUUID(), null, A_BODY), false);
        run(completed, "completed", null, 3, 40, 2, 2, 1200L, 90L);
        UUID partial = job(note("부분-" + UUID.randomUUID(), null, A_BODY), false);
        run(partial, "partial", "TIMEOUT", 18, 2140, 2, 1, null, null);
        UUID skipped = job(note("건너뜀-" + UUID.randomUUID(), null, A_BODY), false);
        run(skipped, "skipped", "TIME_BUDGET", 0, 0, 0, 0, null, null);
        UUID failed = job(note("실패-" + UUID.randomUUID(), null, A_BODY), false);
        run(failed, "failed", "UNAVAILABLE", 5, 10, 1, 0, null, 7L);
        jdbc.update("update analysis_analogy_run set finished_at=started_at+interval '1500 milliseconds' where job_id=?", completed);
        jdbc.update("update analysis_analogy_run set finished_at=started_at+interval '300 seconds' where job_id=?", partial);
        jdbc.update("update analysis_analogy_run set finished_at=started_at+interval '5 seconds' where job_id=?", skipped);
        jdbc.update("update analysis_analogy_run set finished_at=started_at+interval '2 seconds' where job_id=?", failed);

        String zero = "\"feedback\":{\"understood\":0,\"known\":0,\"confused\":0}}";
        assertEquals("{\"status\":\"completed\",\"reason\":null,\"queries\":3,\"candidates\":40,\"attempts\":2,\"cards\":2,\"durationMs\":1500,"
                + "\"inputTokens\":1200,\"outputTokens\":90," + zero, analogy(completed));
        assertEquals("{\"status\":\"partial\",\"reason\":\"TIMEOUT\",\"queries\":18,\"candidates\":2140,\"attempts\":2,\"cards\":1,\"durationMs\":300000,"
                + zero, analogy(partial));
        assertEquals("{\"status\":\"skipped\",\"reason\":\"TIME_BUDGET\",\"queries\":0,\"candidates\":0,\"attempts\":0,\"cards\":0,\"durationMs\":0,"
                + zero, analogy(skipped));
        assertEquals("{\"status\":\"failed\",\"reason\":\"UNAVAILABLE\",\"queries\":5,\"candidates\":10,\"attempts\":1,\"cards\":0,\"durationMs\":2000,"
                + "\"outputTokens\":7," + zero, analogy(failed));

        JsonNode list = json(call("GET", LIST + "?limit=100", null, developer).andExpect(status().isOk()));
        assertFalse(list.toString().contains("analogy"), "목록에는 실행 기록이 없다");
        for (UUID id : List.of(completed, partial, skipped, failed)) {
            call("GET", LIST + "/" + id, null, bearer).andExpect(status().isForbidden());
            call("GET", LIST + "/" + id, null, otherBearer).andExpect(status().isForbidden());
        }
    }

    @Test
    void 대기와_실행_중인_실행은_시각이_없어도_이유_없이_수와_durationMs가_0이다() throws Exception {
        UUID queued = job(note("대기-" + UUID.randomUUID(), null, A_BODY), false);
        jdbc.update("insert into analysis_analogy_run(job_id,user_id,status) values (?,?,'queued')", queued, userId);
        UUID running = job(note("실행 중-" + UUID.randomUUID(), null, A_BODY), false);
        jdbc.update("""
            insert into analysis_analogy_run(job_id,user_id,status,started_at,lease_token,lease_until)
            values (?,?,'running',now()-interval '3 seconds',gen_random_uuid(),now()+interval '60 seconds')
            """, running, userId);
        String zero = "\"queries\":0,\"candidates\":0,\"attempts\":0,\"cards\":0,\"durationMs\":0,\"feedback\":{\"understood\":0,\"known\":0,\"confused\":0}}";
        assertEquals("{\"status\":\"queued\",\"reason\":null," + zero, analogy(queued));
        assertEquals("{\"status\":\"running\",\"reason\":null," + zero, analogy(running));
        // 과거 기록의 YIELDED는 그대로 읽힌다.
        UUID yielded = job(note("양보-" + UUID.randomUUID(), null, A_BODY), false);
        run(yielded, "partial", "YIELDED", 3, 40, 1, 0, null, null);
        assertEquals("YIELDED", json(call("GET", LIST + "/" + yielded, null, developer)).path("analogy").path("reason").asString());
        // 초기화 시험이 표 전체가 비는지 보므로 넣은 행을 지운다.
        jdbc.update("delete from analysis_analogy_run where job_id in (?,?,?)", queued, running, yielded);
    }

    @Test
    void 대기로_되돌린_행과_오래_돈_실행_중_행도_durationMs가_0이고_목록에는_실행_기록이_없다() throws Exception {
        UUID requeued = job(note("되돌림-" + UUID.randomUUID(), null, A_BODY), false);
        // 살아 있다는 표시가 끊겨 대기로 돌아간 행: 시작 시각은 남아 있고 끝난 시각은 없다.
        jdbc.update("insert into analysis_analogy_run(job_id,user_id,status,started_at,requeues) values (?,?,'queued',now()-interval '90 seconds',1)", requeued, userId);
        UUID running = job(note("오래 돎-" + UUID.randomUUID(), null, A_BODY), false);
        jdbc.update("""
            insert into analysis_analogy_run(job_id,user_id,status,started_at,lease_token,lease_until)
            values (?,?,'running',now()-interval '400 seconds',gen_random_uuid(),now()+interval '60 seconds')
            """, running, userId);
        String zero = "\"queries\":0,\"candidates\":0,\"attempts\":0,\"cards\":0,\"durationMs\":0,\"feedback\":{\"understood\":0,\"known\":0,\"confused\":0}}";
        assertEquals("{\"status\":\"queued\",\"reason\":null," + zero, analogy(requeued));
        assertEquals("{\"status\":\"running\",\"reason\":null," + zero, analogy(running));
        JsonNode list = json(call("GET", LIST + "?limit=100", null, developer).andExpect(status().isOk()));
        assertFalse(list.toString().contains("analogy"), "목록에는 실행 기록이 없다");
        for (UUID id : List.of(requeued, running)) {
            JsonNode detail = json(call("GET", LIST + "/" + id, null, developer).andExpect(status().isOk()));
            assertTrue(detail.path("analogy").path("reason").isNull());
            assertFalse(detail.path("analogy").has("inputTokens"));
            assertFalse(detail.path("analogy").has("outputTokens"));
            assertEquals("succeeded", detail.path("status").asString(), "작업은 이미 끝났고 추천 실행만 남았다");
        }
        jdbc.update("delete from analysis_analogy_run where job_id in (?,?)", requeued, running);
    }

    @Test
    void 집계는_비슷한_개념_결과와_피드백을_세지_않고_실행_기록이_따로_센다() throws Exception {
        UUID a = note("A-" + UUID.randomUUID(), null, A_BODY);
        UUID b = note("B-" + UUID.randomUUID(), null, B_BODY);
        UUID job = job(a, true);
        assertEquals(1, jdbc.queryForObject("select count(*) from analysis_analogy where job_id=?", Integer.class, job));
        UUID conclusion = jdbc.queryForObject("select id from analysis_result where job_id=? and kind<>'analogy'", UUID.class, job);
        UUID card = jdbc.queryForObject("select id from analysis_result where job_id=? and kind='analogy'", UUID.class, job);
        assertEquals("sound", jdbc.queryForObject("select soundness from analysis_result where id=?", String.class, card));
        feedback(conclusion, "understood");
        feedback(card, "known");
        feedback(card, "known");
        feedback(card, "confused");
        run(job, "completed", null, 1, 1, 1, 1, null, null);

        JsonNode detail = json(call("GET", LIST + "/" + job, null, developer).andExpect(status().isOk()));
        JsonNode results = detail.path("results");
        assertEquals(1, results.path("total").asLong());
        assertEquals(1, results.path("recommendable").asLong());
        assertEquals(1, results.path("feedback").path("understood").asLong());
        assertEquals(0, results.path("feedback").path("known").asLong());
        assertEquals(0, results.path("feedback").path("confused").asLong());
        JsonNode analogy = detail.path("analogy");
        assertEquals(0, analogy.path("feedback").path("understood").asLong());
        assertEquals(2, analogy.path("feedback").path("known").asLong());
        assertEquals(1, analogy.path("feedback").path("confused").asLong());
        assertNotNull(b);
    }

    @Test
    void 초기화는_카드와_실행_기록과_단계_결과_보관을_비우고_문단_색인은_남기며_다시_분석할_수_있다() throws Exception {
        UUID a = note("초기화 A-" + UUID.randomUUID(), null, A_BODY);
        UUID b = note("초기화 B-" + UUID.randomUUID(), null, B_BODY);
        UUID job = job(a, true);
        run(job, "completed", null, 1, 1, 1, 1, 10L, 20L);
        String hash = AiResponseValidator.hash("memo");
        jdbc.update("insert into analogy_memo(user_id,note_id,stage,input_sha256,value) values (?,?,'hypothesis',?,'{}'::jsonb)", userId, a, hash);
        jdbc.update("insert into analogy_memo(user_id,note_id,other_note_id,stage,input_sha256,value) values (?,?,?,'mapping',?,'{}'::jsonb)",
                userId, a, b, AiResponseValidator.hash("mapping"));
        jdbc.update("insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status) values (?,?,0,?,'seg','emb','ready')",
                a, userId, hash);
        jdbc.update("insert into note_paragraph(id,user_id,note_id,ordinal,heading_path,position_key,start_offset,end_offset,start_line,end_line,body,text_sha256) values (?,?,?,0,'[]'::jsonb,'k',0,5,1,1,'본문',?)",
                UUID.randomUUID(), userId, a, hash);
        for (String table : TABLES) {
            assertTrue(jdbc.queryForObject("select count(*) from " + table, Integer.class) > 0, table);
        }

        JsonNode done = json(call("POST", "/api/developer/users/" + userId + "/analysis-reset", null, developer).andExpect(status().isOk()));
        assertEquals(1, done.path("jobs").asInt());
        assertEquals(2, done.path("results").asInt(), "비슷한 개념 결과도 지운 결과 수에 든다");
        for (String table : TABLES) {
            assertEquals(0, jdbc.queryForObject("select count(*) from " + table, Integer.class), table);
        }
        assertEquals(1, jdbc.queryForObject("select count(*) from note_paragraph_index where user_id=?", Integer.class, userId));
        assertEquals(1, jdbc.queryForObject("select count(*) from note_paragraph where user_id=?", Integer.class, userId));
        assertEquals(2, jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId));

        UUID again = job(a, true);
        run(again, "completed", null, 1, 1, 1, 1, null, null);
        assertEquals("completed", json(call("GET", LIST + "/" + again, null, developer)).path("analogy").path("status").asString());
        call("POST", "/api/developer/users/" + userId + "/analysis-reset", null, developer).andExpect(status().isOk());
        call("POST", "/api/developer/users/" + userId + "/analysis-reset", null).andExpect(status().isForbidden());
    }

    /** 실행 기록의 글자. 시각 세 필드(queuedAt·startedAt·finishedAt)는 늘 오는지만 보고 뺀다(값은 DeveloperJobTimelineIntegrationTest가 본다). */
    private String analogy(UUID job) throws Exception {
        JsonNode run = json(call("GET", LIST + "/" + job, null, developer).andExpect(status().isOk())).path("analogy");
        for (String field : List.of("queuedAt", "startedAt", "finishedAt")) {
            assertTrue(run.has(field), field);
            ((ObjectNode) run).remove(field);
        }
        return run.toString();
    }

    private void run(UUID job, String status, String reason, int queries, int candidates, int attempts, int cards, Long in, Long out) {
        jdbc.update("""
            insert into analysis_analogy_run(job_id,user_id,status,reason,queries,candidates,attempts,cards,input_tokens,output_tokens,started_at,finished_at)
            values (?,?,?,?,?,?,?,?,?,?,now(),now())
            """, job, userId, status, reason, queries, candidates, attempts, cards, in, out);
    }

    private void feedback(UUID result, String action) {
        jdbc.update("insert into recommendation_feedback(id,user_id,result_id,action) values (?,?,?,?)", UUID.randomUUID(), userId, result, action);
    }

    /** 노트 하나를 분석해 끝낸 작업. withCard면 새 결론 결과 하나와 비슷한 개념 카드 하나를 함께 게시한다. */
    private UUID job(UUID note, boolean withCard) throws Exception {
        work.submit(userId, note);
        Work claimed = work.claim();
        List<JsonNode> results = List.of();
        if (withCard) {
            results = List.of(conclusion(claimed));
            var docs = claimed.documents();
            assertTrue(docs.size() >= 2);
            UUID other = UUID.fromString(docs.stream().map(d -> d.path("noteId").asString()).filter(id -> !id.equals(note.toString())).findFirst().orElseThrow());
            String aBody = jdbc.queryForObject("select body from note where id=?", String.class, note);
            String bBody = jdbc.queryForObject("select body from note where id=?", String.class, other);
            String aQuote = aBody.substring(0, 10), bQuote = bBody.substring(0, 10);
            var card = new AnalogyCard(new AnalogyCard.Side(note, 0, List.of("A"), "A|k|0", AiResponseValidator.hash(aBody)),
                    new AnalogyCard.Side(other, 0, List.of("B"), "B|k|0", AiResponseValidator.hash(bBody)),
                    "공통 발상 문장", "다른 점 문장", 0.8,
                    List.of(new AnalogyCard.Item("가", "나", 0, 10, aQuote, 0, 10, bQuote)));
            tx.executeWithoutResult(status -> analogyResults.publish(claimed, List.of(card)));
        }
        work.complete(claimed, new PipelineOutput(List.of(), List.of(), results));
        return claimed.id();
    }

    private ObjectNode conclusion(Work job) {
        ObjectNode result = mapper.createObjectNode();
        UUID id = UUID.randomUUID();
        result.put("id", id.toString()).put("ref", "synthetic-result").put("identitySha256", AiResponseValidator.hash(id.toString()));
        result.put("kind", "derivation").put("conclusion", "결론 문장");
        result.putArray("conditions").add("조건");
        result.putArray("trace").add("계산");
        result.putObject("detail").put("hypothesis", false);
        result.put("derivationStatus", "conclusion").put("soundness", "sound");
        var novelty = result.putArray("noveltyNoteIds");
        var evidence = result.putArray("evidence");
        result.putArray("dependsOn");
        for (var doc : job.documents()) {
            novelty.add(doc.path("noteId").asString());
            var span = evidence.addObject();
            span.set("snapshotId", doc.path("snapshotId"));
            span.put("claimRef", "premise").put("startOffset", 0).put("endOffset", 1).put("quote", doc.path("body").asString().substring(0, 1));
        }
        return result;
    }

    private static List<String> names(JsonNode node) {
        var out = new java.util.ArrayList<String>();
        node.propertyNames().forEach(out::add);
        return out;
    }
}
