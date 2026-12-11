package com.example.capstone.analysis;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
import com.example.capstone.analysis.domain.LinkCard;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.repository.LinkResultRepository;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 개발자 대시보드에서 노트 하나의 분석 과정 따라가기(docs #105): 노트 필터, 노트 제목, 연결형 실행 기록, 저장한 카드. */
@SpringBootTest(properties = {"capstone.ai.enabled=true", "capstone.ai.execution.worker-enabled=false",
        "capstone.ai.execution.poll-ms=3600000", "capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class DeveloperJobTimelineIntegrationTest extends ApiIntegrationSupport {
    private static final String LIST = "/api/developer/analysis-jobs";
    private static final String A_QUOTE = "클라이언트는 응답 시간이 초과되면 같은 요청을 재전송한다.";
    private static final String B_QUOTE = "멱등한 연산은 여러 번 실행해도 한 번 실행한 것과 결과가 같다.";
    private static final String A_BODY = "# 재시도 정책\n\n네트워크는 언제든 끊길 수 있다. " + A_QUOTE + "\n";
    private static final String B_BODY = "# HTTP 메서드\n\n" + B_QUOTE + " PUT과 DELETE가 그렇다.\n";
    /** 90 코드 포인트(앞 30자는 한글, 뒤 60자는 UTF-16 두 칸을 쓰는 글자). 앞 80 코드 포인트만 와야 한다. */
    private static final String LONG = "가".repeat(30) + "😀".repeat(60);
    private static final LinkCard.Source SOURCE = new LinkCard.Source("HTTP 명세는 PUT·DELETE를 멱등 메서드로 정한다.", "https://www.rfc-editor.org/rfc/rfc9110");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired AnalysisWorkService work;
    @Autowired AnalogyResultRepository analogyResults;
    @Autowired LinkResultRepository linkResults;
    @Autowired TransactionTemplate tx;
    UUID developerId;
    String developer;

    @BeforeEach
    void developer() {
        developerId = users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now())).getId();
        developer = tokens.issue(developerId);
    }

    @Test
    void 본인_노트의_작업은_제목과_연결형_실행과_저장한_카드를_준다() throws Exception {
        String aTitle = "재시도 정책-" + UUID.randomUUID(), bTitle = "HTTP 메서드-" + UUID.randomUUID();
        UUID a = note(aTitle, A_BODY, developer);
        note(bTitle, B_BODY, developer);
        UUID job = jobWithCards(developerId, a);
        jdbc.update("""
            insert into analysis_link_run(job_id,user_id,status,queued_at,started_at,finished_at,sentences,candidates,useful,attempts,cards,held,known,held_reasons,input_tokens,output_tokens)
            values (?,?,'completed','2026-12-11T02:30:00Z','2026-12-11T02:30:05Z','2026-12-11T02:30:50Z',64,60,10,2,1,1,0,'{"WEAK_LINK":1}'::jsonb,16038,2100)
            """, job, developerId);
        jdbc.update("insert into analysis_link_call(user_id,job_id,called_at) values (?,?,'2026-12-11T02:30:38Z'),(?,?,'2026-12-11T02:30:22Z')",
                developerId, job, developerId, job);
        jdbc.update("""
            insert into analysis_analogy_run(job_id,user_id,status,queued_at,started_at,finished_at,queries,candidates,attempts,cards)
            values (?,?,'completed','2026-12-11T02:29:00Z','2026-12-11T02:29:10Z','2026-12-11T02:29:40Z',3,40,1,1)
            """, job, developerId);

        JsonNode detail = json(call("GET", LIST + "/" + job, null, developer).andExpect(status().isOk()));
        assertEquals(List.of("id", "user", "noteId", "noteTitle", "noteVersion", "status", "lifecycleState", "failureCode", "attempt", "createdAt",
                "retractedAt", "startedAt", "finishedAt", "durationMs", "extractor", "deadline", "stages", "inputs", "results", "analogy", "link", "cards"),
                names(detail));
        assertEquals(aTitle, detail.path("noteTitle").asString());

        JsonNode link = detail.path("link");
        assertEquals(List.of("status", "reason", "queuedAt", "startedAt", "finishedAt", "sentences", "candidates", "useful", "attempts", "cards",
                "held", "known", "heldReasons", "inputTokens", "outputTokens", "calls"), names(link));
        assertEquals("completed", link.path("status").asString());
        assertTrue(link.path("reason").isNull());
        assertEquals(Instant.parse("2026-12-11T02:30:00Z"), Instant.parse(link.path("queuedAt").asString()));
        assertEquals(Instant.parse("2026-12-11T02:30:50Z"), Instant.parse(link.path("finishedAt").asString()));
        assertEquals(64, link.path("sentences").asInt());
        assertEquals(1, link.path("heldReasons").path("WEAK_LINK").asInt());
        assertEquals(16038, link.path("inputTokens").asLong());
        assertEquals(List.of(Instant.parse("2026-12-11T02:30:22Z"), Instant.parse("2026-12-11T02:30:38Z")),
                link.path("calls").valueStream().map(t -> Instant.parse(t.asString())).toList(), "부른 순");

        JsonNode analogy = detail.path("analogy");
        assertEquals(Instant.parse("2026-12-11T02:29:00Z"), Instant.parse(analogy.path("queuedAt").asString()));
        assertEquals(Instant.parse("2026-12-11T02:29:10Z"), Instant.parse(analogy.path("startedAt").asString()));
        assertEquals(Instant.parse("2026-12-11T02:29:40Z"), Instant.parse(analogy.path("finishedAt").asString()));

        JsonNode cards = detail.path("cards");
        assertEquals(List.of("conclusion", "analogy", "link"), cards.valueStream().map(c -> c.path("kind").asString()).toList());
        String expected = LONG.substring(0, LONG.offsetByCodePoints(0, 80));
        for (JsonNode card : cards) {
            assertEquals(List.of("kind", "otherNoteTitle", "conclusion", "createdAt"), names(card));
            assertEquals(bTitle, card.path("otherNoteTitle").asString(), card.path("kind").asString());
            assertNotNull(Instant.parse(card.path("createdAt").asString()));
        }
        assertEquals(expected, cards.get(0).path("conclusion").asString());
        assertEquals(80, expected.codePointCount(0, expected.length()));
        assertEquals("공통 발상 문장", cards.get(1).path("conclusion").asString());
        assertEquals("연결 결론 문장", cards.get(2).path("conclusion").asString());

        JsonNode row = listed(job);
        assertEquals(aTitle, row.path("noteTitle").asString());
        assertFalse(row.has("cards"));
        assertFalse(row.has("link"));
    }

    @Test
    void 남의_노트의_작업은_제목이_null이고_카드_필드가_없다() throws Exception {
        UUID a = note("남의 노트-" + UUID.randomUUID(), A_BODY, bearer);
        note("남의 짝 노트-" + UUID.randomUUID(), B_BODY, bearer);
        UUID job = jobWithCards(userId, a);
        jdbc.update("""
            insert into analysis_link_run(job_id,user_id,status,reason,started_at,finished_at,sentences,candidates,attempts)
            values (?,?,'failed','AI_UNAVAILABLE',now()-interval '3 seconds',now(),12,8,1)
            """, job, userId);
        jdbc.update("insert into analysis_link_call(user_id,job_id) values (?,?)", userId, job);

        String body = call("GET", LIST + "/" + job, null, developer).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode detail = mapper.readTree(body);
        assertTrue(detail.has("noteTitle"));
        assertTrue(detail.path("noteTitle").isNull());
        assertFalse(detail.has("cards"));
        assertFalse(body.contains("남의"), "다른 사용자의 노트 제목은 어디에도 없다");
        assertFalse(body.contains("연결 결론 문장"));
        JsonNode link = detail.path("link");
        assertEquals("failed", link.path("status").asString());
        assertEquals("AI_UNAVAILABLE", link.path("reason").asString());
        assertFalse(link.has("inputTokens"));
        assertFalse(link.has("outputTokens"));
        assertEquals(1, link.path("calls").size());
        assertTrue(link.path("heldReasons").isObject() && link.path("heldReasons").isEmpty());

        JsonNode row = listed(job);
        assertTrue(row.has("noteTitle"));
        assertTrue(row.path("noteTitle").isNull());
    }

    @Test
    void 대기_중인_연결형_실행은_시각이_null이고_실행이_없는_작업에는_link가_없다() throws Exception {
        UUID a = note("대기-" + UUID.randomUUID(), A_BODY, developer);
        note("대기 짝-" + UUID.randomUUID(), B_BODY, developer);
        UUID none = plainJob(developerId, a);
        JsonNode without = json(call("GET", LIST + "/" + none, null, developer).andExpect(status().isOk()));
        assertFalse(without.has("link"));
        assertFalse(without.has("analogy"));
        assertTrue(without.path("cards").isArray() && without.path("cards").isEmpty(), "본인 노트에 카드가 없으면 빈 목록");

        UUID queued = plainJob(developerId, a);
        jdbc.update("insert into analysis_link_run(job_id,user_id,status) values (?,?,'queued')", queued, developerId);
        JsonNode link = json(call("GET", LIST + "/" + queued, null, developer).andExpect(status().isOk())).path("link");
        assertEquals("queued", link.path("status").asString());
        assertTrue(link.path("reason").isNull());
        assertNotNull(Instant.parse(link.path("queuedAt").asString()));
        assertTrue(link.has("startedAt") && link.path("startedAt").isNull());
        assertTrue(link.has("finishedAt") && link.path("finishedAt").isNull());
        assertEquals(0, link.path("attempts").asInt());
        assertTrue(link.path("calls").isArray() && link.path("calls").isEmpty());

        jdbc.update("insert into analysis_analogy_run(job_id,user_id,status) values (?,?,'queued')", queued, developerId);
        JsonNode analogy = json(call("GET", LIST + "/" + queued, null, developer).andExpect(status().isOk())).path("analogy");
        assertNotNull(Instant.parse(analogy.path("queuedAt").asString()));
        assertTrue(analogy.has("startedAt") && analogy.path("startedAt").isNull());
        assertTrue(analogy.has("finishedAt") && analogy.path("finishedAt").isNull());
        jdbc.update("delete from analysis_analogy_run where job_id=?", queued);
    }

    @Test
    void 짝_노트를_지우면_카드의_짝_제목이_null이다() throws Exception {
        UUID a = note("남는 노트-" + UUID.randomUUID(), A_BODY, developer);
        UUID b = note("지울 노트-" + UUID.randomUUID(), B_BODY, developer);
        UUID job = jobWithCards(developerId, a);
        call("DELETE", "/api/notes/" + b, null, developer).andExpect(status().is2xxSuccessful());
        JsonNode cards = json(call("GET", LIST + "/" + job, null, developer).andExpect(status().isOk())).path("cards");
        assertEquals(3, cards.size());
        cards.forEach(card -> assertTrue(card.path("otherNoteTitle").isNull(), card.path("kind").asString()));
    }

    @Test
    void 노트로_거르고_잘못된_noteId는_400이다() throws Exception {
        UUID a = note("거름 A-" + UUID.randomUUID(), A_BODY, developer);
        UUID b = note("거름 B-" + UUID.randomUUID(), B_BODY, developer);
        UUID first = plainJob(developerId, a);
        UUID second = plainJob(developerId, b);

        JsonNode onlyA = json(call("GET", LIST + "?noteId=" + a + "&limit=100", null, developer).andExpect(status().isOk()));
        assertEquals(List.of(first.toString()), onlyA.path("jobs").valueStream().map(r -> r.path("id").asString()).toList());
        JsonNode onlyB = json(call("GET", LIST + "?noteId=" + b, null, developer).andExpect(status().isOk()));
        assertEquals(List.of(second.toString()), onlyB.path("jobs").valueStream().map(r -> r.path("id").asString()).toList());
        JsonNode upper = json(call("GET", LIST + "?noteId=" + a.toString().toUpperCase(), null, developer).andExpect(status().isOk()));
        assertEquals(1, upper.path("jobs").size(), "jobId처럼 대소문자는 가리지 않는다");
        assertTrue(json(call("GET", LIST + "?noteId=" + UUID.randomUUID(), null, developer).andExpect(status().isOk())).path("jobs").isEmpty());

        for (String value : List.of("abc", a.toString().replace("-", ""), a.toString() + "0", "")) {
            JsonNode error = json(call("GET", LIST + "?noteId=" + value, null, developer).andExpect(status().isBadRequest()));
            assertEquals("VALIDATION_FAILED", error.path("error").path("code").asString());
            assertEquals("noteId", error.path("error").path("details").path("fields").get(0).path("field").asString(), value);
        }
        call("GET", LIST + "?noteId=abc", null, bearer).andExpect(status().isForbidden());
    }

    private UUID note(String title, String body, String token) throws Exception {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("title", title);
        fields.put("topicId", null);
        fields.put("body", body);
        return UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(fields), token)
                .andExpect(status().isCreated())).path("id").asString());
    }

    private UUID plainJob(UUID user, UUID note) throws Exception {
        work.submit(user, note);
        Work claimed = work.claim();
        work.complete(claimed, new PipelineOutput(List.of(), List.of(), List.of()));
        return claimed.id();
    }

    /** 요청 노트 a와 다른 노트 하나로 끝낸 작업. 새 결론 하나, 비슷한 개념 카드 하나, 연결형 카드 하나를 저장한다. */
    private UUID jobWithCards(UUID user, UUID a) throws Exception {
        work.submit(user, a);
        Work claimed = work.claim();
        UUID other = UUID.fromString(claimed.documents().stream().map(d -> d.path("noteId").asString())
                .filter(id -> !id.equals(a.toString())).findFirst().orElseThrow());
        String aBody = jdbc.queryForObject("select body from note where id=?", String.class, a);
        String bBody = jdbc.queryForObject("select body from note where id=?", String.class, other);
        var analogy = new AnalogyCard(new AnalogyCard.Side(a, 0, List.of("A"), "A|k|0", AiResponseValidator.hash(aBody)),
                new AnalogyCard.Side(other, 0, List.of("B"), "B|k|0", AiResponseValidator.hash(bBody)),
                "공통 발상 문장", "다른 점 문장", 0.8,
                List.of(new AnalogyCard.Item("가", "나", 0, 10, aBody.substring(0, 10), 0, 10, bBody.substring(0, 10))));
        tx.executeWithoutResult(status -> analogyResults.publish(claimed, List.of(analogy)));
        work.complete(claimed, new PipelineOutput(List.of(), List.of(), List.of(conclusion(claimed))));
        int aStart = aBody.indexOf(A_QUOTE), bStart = bBody.indexOf(B_QUOTE);
        var link = new LinkCard(new LinkCard.Side(a, 0, aStart, aStart + A_QUOTE.length(), A_QUOTE),
                new LinkCard.Side(other, 0, bStart, bStart + B_QUOTE.length(), B_QUOTE),
                "연결 결론 문장", SOURCE, "derived", List.of(), AiResponseValidator.hash("timeline-pair:" + claimed.id()));
        tx.executeWithoutResult(status -> linkResults.publish(user, claimed.id(), List.of(link)));
        assertEquals(3, jdbc.queryForObject("select count(*) from analysis_result where job_id=?", Integer.class, claimed.id()));
        return claimed.id();
    }

    private ObjectNode conclusion(Work job) {
        ObjectNode result = mapper.createObjectNode();
        UUID id = UUID.randomUUID();
        result.put("id", id.toString()).put("ref", "synthetic-result").put("identitySha256", AiResponseValidator.hash(id.toString()));
        result.put("kind", "derivation").put("conclusion", LONG);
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

    private JsonNode listed(UUID job) throws Exception {
        JsonNode all = json(call("GET", LIST + "?limit=100", null, developer).andExpect(status().isOk()));
        return all.path("jobs").valueStream().filter(row -> job.toString().equals(row.path("id").asString())).findFirst().orElseThrow();
    }

    private static List<String> names(JsonNode node) {
        var out = new ArrayList<String>();
        node.propertyNames().forEach(out::add);
        return out;
    }
}
