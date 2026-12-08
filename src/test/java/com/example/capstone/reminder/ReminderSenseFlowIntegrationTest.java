package com.example.capstone.reminder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.reminder.domain.ReminderSense;
import com.example.capstone.reminder.repository.ReminderSenseDecisionRepository;
import com.example.capstone.reminder.worker.ReminderSenseWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 알림의 다른 뜻 판정 흐름(#243, docs #77)을 판정 사용 설정을 켠 컨텍스트에서 본다. 합성 AI와 실제 분석 worker가 분석 작업을 완료하고(완료 트랜잭션이 대기 행을 만든다),
 * 판정 전용 worker가 그 실행을 돌려 가짜 판정 경로(FakeReminderSense)에 묻고 저장한다. 실패 표·상한·삭제·임대는 분석 결과를 표에 직접 넣고 대기 행을 만들어 본다.
 * 호출 제한(2초)과 실행 마감(6초)은 시험을 빨리 끝내려고 줄였다. 노트는 모두 지어낸 것이다.
 */
@SpringBootTest(properties = {"capstone.ai.enabled=true", "capstone.ai.pipeline.synthetic-stub=true", "capstone.ai.execution.budget-microunits=1000",
        "capstone.ai.execution.currency=KRW", "capstone.ai.execution.worker-enabled=false", "capstone.ai.execution.readiness-cache=0s",
        "capstone.ai.client.retry-base=0s", "capstone.reminder.sense.call-seconds=2", "capstone.reminder.sense.run-limit=6s",
        "capstone.reminder.sense.heartbeat=1s"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(SenseDecisionOn.class)
class ReminderSenseFlowIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server = new SyntheticPipelineServer();
    static final FakeReminderSense sense = new FakeReminderSense();
    static final Path policy = policy();

    static Path policy() {
        try {
            Path path = Files.createTempFile("synthetic-policy-", ".json");
            Files.writeString(path, SyntheticPipelineServer.POLICY);
            return path;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url", () -> server.uri().toString());
        p.add("capstone.ai.client.service-token", () -> SyntheticPipelineServer.TOKEN);
        p.add("capstone.ai.pipeline.policy-file", policy::toString);
    }

    @AfterAll
    static void cleanup() throws Exception {
        server.close();
        Files.delete(policy);
    }

    static final String DEADLOCK = "교착 상태는 프로세스들이 서로 가진 자원을 기다리며 영원히 멈춰 있는 상태이다.";
    static final String STARVATION = "기아 상태는 우선순위가 낮은 프로세스가 자원을 끝내 받지 못하는 상태이다.";
    static final String RACE = "경쟁 조건은 여러 스레드가 같은 자원에 접근하는 순서에 따라 결과가 달라지는 상황이다.";
    static final String OLD = "# 동기화 정리\n\n" + DEADLOCK + "\n" + STARVATION + "\n" + RACE + "\n";
    static final String NOW_LINE = "교착 상태가 생기면 한쪽 트랜잭션을 되돌린다.";
    static final String PRIVATE_LINE = "잠금은 되도록 짧게 잡고 이 문장은 AI에 나가면 안 된다.";
    static final List<String> KEYWORDS = List.of("교착 상태", "기아 상태", "경쟁 조건");

    @Autowired AnalysisWorker worker;
    @Autowired ReminderSenseWorker senseWorker;
    @Autowired ReminderSenseDecisionRepository decisions;

    @BeforeEach
    void reset() {
        server.mode = "normal";
        server.requests.clear();
        server.paths.clear();
        server.keywords = KEYWORDS;
        server.handlers.put(FakeReminderSense.PATH, sense);
        sense.reset();
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
        jdbc.update("delete from reminder_sense_run where status in ('queued','running')");
        flag(true, "all");
    }

    // ---------------------------------------------------------------- 분석 뒤의 정상 흐름

    @Test
    void 분석이_끝나면_판정을_묻고_저장하며_다시_분석해도_저장된_쌍은_다시_묻지_않는다() throws Exception {
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, OLD);
        UUID now = note("트랜잭션과 잠금", db, NOW_LINE + "\n" + PRIVATE_LINE + "\n");
        analyze(old);
        assertEquals(List.of("queued", "0"), run(old));
        drain();
        assertEquals(List.of("completed", "0", "0"), result(old));    // 예전 노트만 분석됐을 때는 물을 쌍이 없다
        assertEquals(0, sense.received.size());

        UUID job = analyze(now);
        assertEquals(job.toString(), jdbc.queryForObject("select cast(job_id as text) from reminder_sense_run where note_id=?", String.class, now));
        drain();
        assertEquals(List.of("completed", "1", "1"), result(now));
        assertEquals(1, sense.received.size());
        FakeReminderSense.Received request = sense.received.getFirst();
        assertEquals(List.of("교착 상태"), request.keywords());
        JsonNode pair = request.json().path("pairs").get(0);
        assertEquals(List.of("pairId", "keyword", "current", "earlier"), fields(pair));
        assertEquals("데이터베이스", pair.path("current").path("topicName").asString());
        assertEquals("트랜잭션과 잠금", pair.path("current").path("title").asString());
        assertEquals(NOW_LINE, pair.path("current").path("sentence").asString());
        assertEquals("운영체제", pair.path("earlier").path("topicName").asString());
        assertEquals("동기화", pair.path("earlier").path("title").asString());
        assertEquals(DEADLOCK, pair.path("earlier").path("sentence").asString());
        assertOutgoing(request, Set.of(userId, otherId, old, now, job));

        List<Map<String, Object>> rows = jdbc.queryForList("select * from reminder_sense_decision where note_id=?", now);
        assertEquals(1, rows.size());
        Map<String, Object> row = rows.getFirst();
        assertEquals(userId, row.get("user_id"));
        assertEquals("교착 상태", row.get("keyword_key"));
        assertEquals(old, row.get("source_note_id"));
        assertEquals(ReminderSense.hash(NOW_LINE, DEADLOCK), row.get("sentence_sha256"));
        assertEquals("reminder-sense-1", row.get("prompt_version"));
        assertEquals("reminder-sense-model", row.get("model"));
        assertEquals(0.9, ((Number) row.get("sense")).doubleValue());
        assertEquals(0.8, ((Number) row.get("explains")).doubleValue());
        assertEquals(List.of(100L, 0L), jdbc.queryForList("select input_tokens,output_tokens from reminder_sense_run where note_id=?", now).stream()
                .flatMap(r -> java.util.stream.Stream.of(((Number) r.get("input_tokens")).longValue(), ((Number) r.get("output_tokens")).longValue())).toList());
        assertEquals(request.json().path("context").path("runId").asString(),
                jdbc.queryForObject("select cast(run_id as text) from reminder_sense_run where note_id=?", String.class, now));

        // 같은 노트를 바꾸지 않고 다시 분석하면 쓸 수 있는 판정이 있으므로 묻지 않는다
        call("POST", "/api/notes/" + now + "/analysis", null).andExpect(status().isAccepted());
        assertTrue(worker.runOne());
        drain();
        assertEquals(1, sense.received.size());
        assertEquals(List.of("completed", "0", "0"), result(now));

        // 새 키워드의 문장을 더하면 새 쌍만 묻는다(교착 상태의 문장은 그대로다)
        update(now, NOW_LINE + "\n" + PRIVATE_LINE + "\n기아 상태를 막으려고 오래 기다린 트랜잭션을 앞으로 올린다.\n");
        analyze(now);
        drain();
        assertEquals(2, sense.received.size());
        assertEquals(List.of("기아 상태"), sense.received.get(1).keywords());
        assertEquals(List.of("completed", "1", "1"), result(now));

        // 교착 상태의 문장이 바뀌면 그 쌍만 다시 묻고 같은 행을 덮어쓴다
        sense.probabilities.put("교착 상태", new double[] {0.1, 0.2});
        String changed = "교착 상태를 풀려면 한쪽 트랜잭션을 되돌린다.";
        update(now, changed + "\n" + PRIVATE_LINE + "\n기아 상태를 막으려고 오래 기다린 트랜잭션을 앞으로 올린다.\n");
        analyze(now);
        drain();
        assertEquals(3, sense.received.size());
        assertEquals(List.of("교착 상태"), sense.received.get(2).keywords());
        assertEquals(changed, sense.received.get(2).json().path("pairs").get(0).path("current").path("sentence").asString());
        Map<String, Object> rewritten = jdbc.queryForMap("select sentence_sha256,sense,explains from reminder_sense_decision where note_id=? and keyword_key='교착 상태'", now);
        assertEquals(ReminderSense.hash(changed, DEADLOCK), rewritten.get("sentence_sha256"));
        assertEquals(0.1, ((Number) rewritten.get("sense")).doubleValue());
        assertEquals(2, jdbc.queryForObject("select count(*) from reminder_sense_decision where note_id=?", Integer.class, now));
        // 분석 작업은 모두 성공이고 판정 실행의 상태는 분석 작업에 닿지 않는다
        assertEquals(0, jdbc.queryForObject("select count(*) from analysis_job where user_id=? and status<>'succeeded'", Integer.class, userId));
    }

    @Test
    void 한_요청의_쌍은_표시_순서로_싣는다() throws Exception {
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, OLD);
        String body = "# 기아 상태\n\n교착 상태가 생기면 트랜잭션을 되돌린다. 교착 상태는 드물다.\n**경쟁 조건** 도 본다.\n";
        UUID now = note("트랜잭션", db, body);
        analyze(old);
        analyze(now);
        drain();
        assertEquals(1, sense.received.size());
        // 제목·소제목에 있음, 굵은 글씨, 언급 수 순이다(api/rules.md "개수와 표시 위치")
        assertEquals(List.of("기아 상태", "경쟁 조건", "교착 상태"), sense.received.getFirst().keywords());
        List<String> sentences = sense.received.getFirst().json().path("pairs").valueStream().map(p -> p.path("current").path("sentence").asString()).toList();
        assertEquals(List.of("기아 상태", "**경쟁 조건** 도 본다.", "교착 상태가 생기면 트랜잭션을 되돌린다."), sentences);
        assertEquals(List.of("completed", "3", "3"), result(now));
    }

    @Test
    void reminder가_꺼진_계정은_대기_행이_없고_AI에_묻지_않는다() throws Exception {
        flag(false, "developers");
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, OLD);
        UUID now = note("트랜잭션과 잠금", db, NOW_LINE + "\n");
        analyze(old);
        analyze(now);
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_run where user_id=?", Integer.class, userId));
        assertFalse(senseWorker.runOne());
        assertEquals(0, sense.received.size());
        // 개발자 계정만 단계에서 개발자가 아닌 계정도 같다
        flag(true, "developers");
        analyze(now);
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_run where user_id=?", Integer.class, userId));
        // 대기 행을 만든 뒤 꺼지면 실행을 시작할 때 건너뛴다
        flag(true, "all");
        analyze(now);
        assertEquals(List.of("queued", "0"), run(now));
        flag(false, "developers");
        drain();
        assertEquals(List.of("skipped", "DISABLED", "0", "0"), closed(now));
        assertEquals(0, sense.received.size());
    }

    // ---------------------------------------------------------------- 실패 표

    @Test
    void AI가_꺼져_있으면_503_404_405는_다시_보내지_않고_건너뛴다() throws Exception {
        for (int code : new int[] {503, 404, 405}) {
            Fixture f = fixture();
            sense.handler = r -> FakeReminderSense.Reply.error(code, code == 503 ? "SERVICE_UNAVAILABLE" : "NOT_FOUND");
            drain();
            assertEquals(List.of("skipped", "UNAVAILABLE", "1", "0"), closed(f.now()), "HTTP " + code);
            assertEquals(1, sense.received.size(), "HTTP " + code);
            assertNoDecisions(f);
            sense.reset();
        }
    }

    @Test
    void 일시_오류는_한_번_더_보내고_또_실패하면_AI_ERROR다() throws Exception {
        Fixture f = fixture();
        int[] count = {0};
        sense.handler = r -> count[0]++ == 0 ? new FakeReminderSense.Reply(429, "{\"error\":{\"code\":\"AI_BUSY\"}}", Map.of("Retry-After", "1"), 0)
                : sense.normal(r);
        drain();
        assertEquals(List.of("completed", "", "1", "1"), closed(f.now()));
        assertEquals(2, sense.received.size());
        // 다시 보낼 때 본문 바이트·Idempotency-Key·X-Attempt-Id는 같고 X-Request-Id만 새로 만든다
        var first = sense.received.get(0);
        var second = sense.received.get(1);
        assertArrayEquals(first.body(), second.body());
        assertEquals(first.header("Idempotency-Key"), second.header("Idempotency-Key"));
        assertEquals(first.header("X-Attempt-Id"), second.header("X-Attempt-Id"));
        assertNotEquals(first.header("X-Request-Id"), second.header("X-Request-Id"));

        for (String kind : List.of("500", "502", "504", "timeout")) {
            sense.reset();
            Fixture g = fixture();
            sense.handler = switch (kind) {
                case "500" -> r -> FakeReminderSense.Reply.error(500, "INTERNAL_ERROR");
                case "502" -> r -> FakeReminderSense.Reply.error(502, "MODEL_PROVIDER_ERROR");
                case "504" -> r -> FakeReminderSense.Reply.error(504, "MODEL_TIMEOUT");
                default -> r -> new FakeReminderSense.Reply(200, sense.response(r).toString(), Map.of(), 2500);
            };
            drain();
            assertEquals(List.of("failed", "AI_ERROR", "1", "0"), closed(g.now()), kind);
            assertEquals(2, sense.received.size(), kind);
            assertNoDecisions(g);
        }
    }

    @Test
    void 그_밖의_오류는_다시_보내지_않고_AI_ERROR다() throws Exception {
        for (String code : List.of("400:VALIDATION_FAILED", "409:INPUT_IDENTITY_MISMATCH", "422:VALIDATION_FAILED", "502:INVALID_MODEL_OUTPUT", "401:UNAUTHENTICATED")) {
            sense.reset();
            Fixture f = fixture();
            String[] parts = code.split(":");
            sense.handler = r -> FakeReminderSense.Reply.error(Integer.parseInt(parts[0]), parts[1]);
            drain();
            assertEquals(List.of("failed", "AI_ERROR", "1", "0"), closed(f.now()), code);
            assertEquals(1, sense.received.size(), code);
        }
    }

    @Test
    void 응답이_검증에_어긋나면_아무것도_저장하지_않는다() throws Exception {
        List<java.util.function.Consumer<ObjectNode>> broken = List.of(
                out -> ((ObjectNode) out.path("decisions").get(0)).remove("explains"),                          // 스키마
                out -> ((ObjectNode) out.path("decisions").get(0)).put("sense", 1.5),                            // 확률 범위
                out -> ((ObjectNode) out.path("meta")).put("promptVersion", "reminder-sense-2"),                  // 질문 판
                out -> ((ObjectNode) out.path("meta")).put("profileVersion", "reminder-sense-decisions-2"),       // profile
                out -> ((ObjectNode) out.path("context")).put("callId", UUID.randomUUID().toString()),           // context
                out -> ((ObjectNode) out.path("decisions").get(0)).put("pairId", UUID.randomUUID().toString()),  // 쌍 대응
                out -> ((ArrayNode) out.path("decisions")).add(out.path("decisions").get(0).deepCopy()),         // 쌍 수
                out -> out.put("extra", 1));                                                                     // 모르는 필드
        int i = 0;
        for (var change : broken) {
            sense.reset();
            Fixture f = fixture();
            sense.handler = r -> {
                ObjectNode out = sense.response(r);
                change.accept(out);
                return FakeReminderSense.Reply.json(200, out.toString());
            };
            drain();
            assertEquals(List.of("failed", "INVALID_RESPONSE", "1", "0"), closed(f.now()), "경우 " + i);
            assertEquals(1, sense.received.size(), "경우 " + i);
            assertNoDecisions(f);
            i++;
        }
    }

    @Test
    void 실행_마감을_넘기면_TIMEOUT으로_닫고_다시_대기로_돌리지_않는다() throws Exception {
        Fixture f = fixture();
        sense.handler = r -> new FakeReminderSense.Reply(429, "{\"error\":{\"code\":\"AI_BUSY\"}}", Map.of("Retry-After", "30"), 0);
        long started = System.nanoTime();
        drain();
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(15));
        assertEquals(List.of("failed", "TIMEOUT", "1", "0"), closed(f.now()));
        assertEquals(1, sense.received.size());
        assertFalse(senseWorker.runOne());
    }

    // ---------------------------------------------------------------- 상한과 사용자

    @Test
    void 한_노트에서_한_번에_묻는_쌍은_표시_순서로_40개까지다() throws Exception {
        List<String> names = new ArrayList<>();
        StringBuilder oldBody = new StringBuilder("# 용어집\n\n"), nowBody = new StringBuilder("# 이어서\n\n");
        for (int i = 1; i <= 45; i++) {
            String name = "가상 용어 %02d".formatted(i);
            names.add(name);
            oldBody.append(name).append("은 시험을 위해 지어낸 개념이다.\n");
            nowBody.append(name).append(" 다음 장에서 다시 쓴다.\n");
        }
        UUID a = topic("가 과목"), b = topic("나 과목");
        UUID old = note("용어집", a, oldBody.toString());
        UUID now = note("이어서", b, nowBody.toString());
        analyzeFixture(userId, old, names);
        analyzeFixture(userId, now, names);
        enqueue(userId, now);
        drain();
        assertEquals(1, sense.received.size());
        assertEquals(names.subList(0, 40), sense.received.getFirst().keywords());
        assertEquals(List.of("completed", "", "40", "40"), closed(now));
        // 다음 실행은 남은 쌍만 묻는다
        enqueue(userId, now);
        drain();
        assertEquals(names.subList(40, 45), sense.received.get(1).keywords());
        assertEquals(45, jdbc.queryForObject("select count(*) from reminder_sense_decision where note_id=?", Integer.class, now));
    }

    @Test
    void 두_계정의_노트는_섞이지_않고_판정은_그_계정에만_저장된다() throws Exception {
        Fixture mine = fixture();
        UUID theirOs = topicAs(otherBearer, "다른 운영체제"), theirDb = topicAs(otherBearer, "다른 데이터베이스");
        UUID theirOld = noteAs(otherBearer, "남의 동기화", theirOs, OLD);
        UUID theirNow = noteAs(otherBearer, "남의 트랜잭션", theirDb, NOW_LINE + "\n");
        analyzeFixture(otherId, theirOld, KEYWORDS);
        analyzeFixture(otherId, theirNow, KEYWORDS);
        enqueue(otherId, theirNow);
        drain();
        assertEquals(2, sense.received.size());
        for (var request : sense.received) {
            List<String> titles = request.json().path("pairs").valueStream()
                    .flatMap(p -> java.util.stream.Stream.of(p.path("current").path("title").asString(), p.path("earlier").path("title").asString())).toList();
            boolean theirs = titles.contains("남의 트랜잭션");
            for (String title : titles) {
                assertEquals(theirs, title.startsWith("남의 "), "한 요청은 한 사용자의 노트만 싣는다: " + titles);
            }
            assertOutgoing(request, Set.of(mine.user(), otherId, mine.old(), mine.now(), theirOld, theirNow));
        }
        assertEquals(List.of(mine.old()), jdbc.queryForList("select source_note_id from reminder_sense_decision where user_id=?", UUID.class, mine.user()));
        assertEquals(List.of(theirOld), jdbc.queryForList("select source_note_id from reminder_sense_decision where user_id=?", UUID.class, otherId));
        // 조회는 user_id로 묶는다: 남의 노트 id로 읽어도 내 행은 없다
        assertTrue(decisions.forNote(otherId, mine.now()).isEmpty());
        assertTrue(decisions.forNote(mine.user(), theirNow).isEmpty());
        assertEquals(1, decisions.forNote(mine.user(), mine.now()).size());
    }

    // ---------------------------------------------------------------- 삭제·다시 대기·임대

    @Test
    void 호출_중에_예전_노트가_지워지면_그_쌍은_저장하지_않고_partial_STALE이다() throws Exception {
        Fixture f = fixture();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        sense.entered = entered;
        sense.release = release;
        Thread runner = Thread.ofPlatform().start(() -> senseWorker.runOne());
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        call("DELETE", "/api/notes/" + f.old(), null, f.token()).andExpect(status().isNoContent());
        release.countDown();
        runner.join(10_000);
        assertEquals(List.of("partial", "STALE", "1", "0"), closed(f.now()));
        assertNoDecisions(f);
    }

    @Test
    void 호출_중에_지금_노트가_지워지면_아무것도_쓰지_않는다() throws Exception {
        Fixture f = fixture();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        sense.entered = entered;
        sense.release = release;
        Thread runner = Thread.ofPlatform().start(() -> senseWorker.runOne());
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        call("DELETE", "/api/notes/" + f.now(), null, f.token()).andExpect(status().isNoContent());
        release.countDown();
        runner.join(10_000);
        assertFalse(runner.isAlive());
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_run where note_id=?", Integer.class, f.now()));
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_decision where note_id=?", Integer.class, f.now()));
    }

    @Test
    void 호출_중에_새_분석이_끝나_다시_대기로_돌면_낡은_실행은_쓰지_않는다() throws Exception {
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, OLD);
        UUID now = note("트랜잭션과 잠금", db, NOW_LINE + "\n");
        analyze(old);
        analyze(now);
        drainOther(now);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        sense.entered = entered;
        sense.release = release;
        Thread runner = Thread.ofPlatform().start(() -> senseWorker.runOne());
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        analyze(now);                                   // 완료 트랜잭션이 실행 중인 행을 다시 대기로 돌린다
        assertEquals(List.of("queued", "0"), run(now));
        release.countDown();
        runner.join(10_000);
        assertEquals(List.of("queued", "0"), run(now));
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_decision where note_id=?", Integer.class, now));
        sense.entered = new CountDownLatch(0);
        sense.release = new CountDownLatch(0);
        drain();
        assertEquals(List.of("completed", "", "1", "1"), closed(now));
    }

    @Test
    void 표시가_끊긴_실행은_두_번까지_대기로_되돌리고_그_뒤에는_LEASE_EXPIRED다() throws Exception {
        Fixture f = fixture();
        jdbc.update("update reminder_sense_run set status='running',lease_token=gen_random_uuid(),lease_until=clock_timestamp()-interval '1 second',started_at=clock_timestamp()-interval '2 minutes' where note_id=?",
                f.now());
        drain();
        assertEquals(List.of("completed", "", "1", "1"), closed(f.now()));
        assertEquals(1, jdbc.queryForObject("select requeues from reminder_sense_run where note_id=?", Integer.class, f.now()));

        Fixture g = fixture();
        jdbc.update("update reminder_sense_run set status='running',requeues=2,lease_token=gen_random_uuid(),lease_until=clock_timestamp()-interval '1 second',started_at=clock_timestamp()-interval '2 minutes' where note_id=?",
                g.now());
        sense.reset();
        assertFalse(senseWorker.runOne());
        assertEquals(List.of("failed", "LEASE_EXPIRED", "0", "0"), closed(g.now()));
        assertEquals(0, sense.received.size());
    }

    // ---------------------------------------------------------------- AI가 거절하는 값, 대기 행 쓰기 실패, 선점 실패

    @Test
    void AI가_거절하는_값이_든_쌍은_빼고_나머지만_묻는다() throws Exception {
        // 대소문자를 접으면 같은 두 키워드: 키는 다르지만(strasse·straße) AI는 casefold로 견줘 한 요청 안에서 겹친다고 본다
        List<String> names = List.of("STRASSE 이론", "Straße 이론", "교착 상태", "기아 상태");
        UUID a = topic("가 과목"), b = topic("나 과목"), c = topic("다 과목");
        UUID old = note("용어집", a, "STRASSE 이론은 시험을 위해 지어낸 개념이다.\nStraße 이론은 시험을 위해 지어낸 다른 개념이다.\n" + DEADLOCK + "\n");
        UUID other = note("기아", c, STARVATION + "\n");
        UUID now = note("이어서", b, "STRASSE 이론과 Straße 이론을 다시 쓴다.\n" + NOW_LINE + "\n기아 상태도 본다.\n");
        analyzeFixture(userId, old, names);
        analyzeFixture(userId, other, names);
        analyzeFixture(userId, now, names);
        // 기아 상태의 예전 노트는 분석이 본 제목에 줄 구분자(U+2028)가 있다: AI는 400으로 거절하므로 그 쌍은 묻지 않는다
        jdbc.update("update analysis_snapshot set title=? where original_note_id=?", "기아\u2028정리", other);
        enqueue(userId, now);
        drain();
        assertEquals(1, sense.received.size());
        assertEquals(List.of("STRASSE 이론", "교착 상태"), sense.received.getFirst().keywords());
        assertEquals(List.of("completed", "", "2", "2"), closed(now));
        assertEquals(Set.of("strasse 이론", "교착 상태"),
                Set.copyOf(jdbc.queryForList("select keyword_key from reminder_sense_decision where note_id=?", String.class, now)));
        // 뺀 쌍은 판정 없이 남는다. 겹침으로 뺀 쌍은 앞의 쌍이 판정을 받은 뒤 다음 실행에서 혼자 묻고, 제목이 거절되는 쌍은 계속 묻지 않는다
        enqueue(userId, now);
        drain();
        assertEquals(2, sense.received.size());
        assertEquals(List.of("Straße 이론"), sense.received.get(1).keywords());
        assertEquals(List.of("completed", "", "1", "1"), closed(now));
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_decision where note_id=? and keyword_key='기아 상태'", Integer.class, now));
    }

    @Test
    void 대기_행_쓰기가_실패해도_분석_완료는_그대로_커밋된다() throws Exception {
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, OLD);
        UUID now = note("트랜잭션과 잠금", db, NOW_LINE + "\n");
        analyze(old);
        jdbc.execute("create or replace function reminder_sense_run_fail() returns trigger language plpgsql as $$ begin raise exception 'test failure'; end $$");
        jdbc.execute("create trigger reminder_sense_run_fail before insert on reminder_sense_run for each row execute function reminder_sense_run_fail()");
        try {
            UUID job = analyze(now);    // 작업이 succeeded로 끝나는지 analyze가 본다
            assertTrue(jdbc.queryForObject("select count(*) from analysis_graph_item where job_id=? and kind='concept'", Integer.class, job) > 0);
            assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_run where note_id=?", Integer.class, now));
            assertEquals("succeeded", jdbc.queryForObject("select lifecycle_state from analysis_job where id=?", String.class, job));
        } finally {
            jdbc.execute("drop trigger reminder_sense_run_fail on reminder_sense_run");
            jdbc.execute("drop function reminder_sense_run_fail()");
        }
        // 다음 분석이 끝나면 다시 대기로 만든다
        analyze(now);
        assertEquals(List.of("queued", "0"), run(now));
    }

    @Test
    void 선점이_이어서_실패하면_잠깐_쉬고_다시_집는다() throws Exception {
        Fixture f = fixture();
        jdbc.execute("create or replace function reminder_sense_run_fail() returns trigger language plpgsql as $$ begin raise exception 'test failure'; end $$");
        jdbc.execute("create trigger reminder_sense_run_fail before update on reminder_sense_run for each row execute function reminder_sense_run_fail()");
        try {
            assertFalse(senseWorker.runOne());
        } finally {
            jdbc.execute("drop trigger reminder_sense_run_fail on reminder_sense_run");
            jdbc.execute("drop function reminder_sense_run_fail()");
        }
        assertFalse(senseWorker.runOne());          // 쉬는 동안은 DB를 보지 않는다
        assertEquals(List.of("queued", "0"), run(f.now()));
        Thread.sleep(1_100);
        drain();
        assertEquals(List.of("completed", "", "1", "1"), closed(f.now()));
    }

    // ---------------------------------------------------------------- 도움 함수

    record Fixture(UUID user, String token, UUID old, UUID now) {
    }

    /**
     * 새 계정의 예전 노트·지금 노트(교착 상태 한 쌍)를 분석 결과 표에 직접 넣고 지금 노트의 대기 행을 만든다. 경우마다 새 계정을 써서
     * 앞 경우의 노트가 세는 수(흔한 키워드)와 예전 노트 고르기에 섞이지 않게 한다.
     */
    private Fixture fixture() throws Exception {
        var user = users.saveAndFlush(new com.example.capstone.user.domain.AppUser("fixture@example.com", "사용자", Instant.now()));
        identities.saveAndFlush(new com.example.capstone.user.domain.UserIdentity(user.getId(), "google", UUID.randomUUID().toString(), user.getEmail(), true, Instant.now()));
        String token = tokens.issue(user.getId());
        UUID os = topicAs(token, "운영체제"), db = topicAs(token, "데이터베이스");
        UUID old = noteAs(token, "동기화", os, OLD);
        UUID now = noteAs(token, "트랜잭션과 잠금", db, NOW_LINE + "\n" + PRIVATE_LINE + "\n");
        analyzeFixture(user.getId(), old, KEYWORDS);
        analyzeFixture(user.getId(), now, KEYWORDS);
        enqueue(user.getId(), now);
        return new Fixture(user.getId(), token, old, now);
    }

    private void assertNoDecisions(Fixture f) {
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_decision where note_id=?", Integer.class, f.now()));
    }

    /** 나가는 요청의 헤더·본문: 계약의 헤더가 있고, 사용자 id·노트 id·작업 id·노트 전문이 어디에도 없다. */
    private void assertOutgoing(FakeReminderSense.Received request, Set<UUID> secrets) throws Exception {
        JsonNode context = request.json().path("context");
        assertEquals(List.of("runId", "attemptId", "callId"), fields(context));
        assertEquals(List.of("context", "pairs"), fields(request.json()));
        assertEquals("Bearer " + SyntheticPipelineServer.TOKEN, request.header("Authorization"));
        assertEquals(context.path("attemptId").asString(), request.header("X-Attempt-Id"));
        assertEquals(context.path("callId").asString(), request.header("Idempotency-Key"));
        UUID.fromString(request.header("X-Request-Id"));
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(request.body())), request.header("X-Input-SHA256"));
        assertTrue(request.header("Content-Type").startsWith("application/json"));
        String all = new String(request.body(), StandardCharsets.UTF_8) + request.headers();
        for (UUID secret : secrets) {
            assertFalse(all.contains(secret.toString()), "요청에 내부 id가 없다");
        }
        assertFalse(all.contains(PRIVATE_LINE), "노트 전문이 나가지 않는다");
        assertFalse(all.contains("# 동기화 정리"), "노트 전문이 나가지 않는다");
        for (JsonNode pair : request.json().path("pairs")) {
            assertEquals(List.of("topicName", "title", "sentence"), fields(pair.path("current")));
            assertEquals(List.of("topicName", "title", "sentence"), fields(pair.path("earlier")));
        }
    }

    private UUID analyze(UUID note) throws Exception {
        UUID job = UUID.fromString(json(call("POST", "/api/notes/" + note + "/analysis", null).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(worker.runOne());
        assertEquals("succeeded", jdbc.queryForObject("select status from analysis_job where id=?", String.class, job),
                () -> jdbc.queryForObject("select coalesce(failure_code,lifecycle_state) from analysis_job where id=?", String.class, job));
        return job;
    }

    private void drain() {
        for (int i = 0; i < 20 && senseWorker.runOne(); i++) {
            // 대기 행이 없을 때까지
        }
    }

    /** note 말고 다른 노트의 대기 행을 먼저 돌린다(note의 행은 그대로 대기). */
    private void drainOther(UUID note) {
        jdbc.update("update reminder_sense_run set queued_at=clock_timestamp()+interval '1 hour' where note_id=? and status='queued'", note);
        senseWorker.runOne();
        jdbc.update("update reminder_sense_run set queued_at=clock_timestamp() where note_id=? and status='queued'", note);
    }

    private List<String> run(UUID note) {
        return jdbc.queryForList("select status,cast(pairs as text) from reminder_sense_run where note_id=?", note).stream()
                .flatMap(r -> java.util.stream.Stream.of((String) r.get("status"), (String) r.get("pairs"))).toList();
    }

    private List<String> result(UUID note) {
        return jdbc.queryForList("select status,cast(pairs as text) p,cast(decided as text) d from reminder_sense_run where note_id=?", note).stream()
                .flatMap(r -> java.util.stream.Stream.of((String) r.get("status"), (String) r.get("p"), (String) r.get("d"))).toList();
    }

    private List<String> closed(UUID note) {
        return jdbc.queryForList("select status,coalesce(reason,'') r,cast(pairs as text) p,cast(decided as text) d from reminder_sense_run where note_id=?", note).stream()
                .flatMap(r -> java.util.stream.Stream.of((String) r.get("status"), (String) r.get("r"), (String) r.get("p"), (String) r.get("d"))).toList();
    }

    private void enqueue(UUID user, UUID note) {
        jdbc.update("""
                insert into reminder_sense_run(user_id,note_id,job_id,status,queued_at) values(?,?,gen_random_uuid(),'queued',clock_timestamp())
                on conflict(user_id,note_id) do update set status='queued',reason=null,pairs=0,decided=0,input_tokens=null,output_tokens=null,requeues=0,
                 lease_token=null,lease_until=null,run_id=null,queued_at=excluded.queued_at,started_at=null,finished_at=null
                """, user, note);
    }

    private void flag(boolean enabled, String audience) {
        jdbc.update("update feature_flag set enabled=?, audience=? where key='reminder'", enabled, audience);
    }

    private void update(UUID note, String body) throws Exception {
        Map<String, Object> row = jdbc.queryForMap("select title,version from note where id=?", note);
        call("PUT", "/api/notes/" + note, mapper.writeValueAsString(Map.of("title", row.get("title"), "body", body, "version", row.get("version"))))
                .andExpect(status().isOk());
    }

    private UUID topicAs(String token, String name) throws Exception {
        return UUID.fromString(json(call("POST", "/api/topics", mapper.writeValueAsString(Map.of("name", name)), token).andExpect(status().isCreated()))
                .path("id").asString());
    }

    private UUID noteAs(String token, String title, UUID topic, String body) throws Exception {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("title", title);
        fields.put("topicId", topic);
        fields.put("body", body);
        return UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(fields), token).andExpect(status().isCreated())).path("id").asString());
    }

    /** 분석 결과(성공한 작업, 지금 본문의 snapshot, 키워드마다 개념 항목)를 분석 작업이 쓰는 표에 직접 넣는다. */
    private void analyzeFixture(UUID user, UUID note, List<String> labels) {
        UUID job = UUID.randomUUID();
        Map<String, Object> row = jdbc.queryForMap("select title,body,version from note where id=?", note);
        jdbc.update("insert into analysis_job(id,note_id,note_version,status,extractor,user_id,lifecycle_state,created_at) values(?,?,?,'succeeded','fixture',?,'succeeded',?)",
                job, note, row.get("version"), user, Timestamp.from(Instant.now()));
        UUID snapshot = UUID.randomUUID();
        String body = (String) row.get("body");
        jdbc.update("""
                insert into analysis_snapshot(id,user_id,job_id,note_id,original_note_id,note_version,input_revision,title,body,body_sha256)
                values(?,?,?,?,?,?,0,?,?,?)
                """, snapshot, user, job, note, note, row.get("version"), row.get("title"), body, AiResponseValidator.hash(body));
        for (String label : labels) {
            if (!body.contains(label)) {
                continue;
            }
            ObjectNode value = mapper.createObjectNode();
            value.put("id", UUID.randomUUID().toString());
            value.put("label", label);
            ArrayNode mentions = value.putArray("mentions");
            for (int at = body.indexOf(label); at >= 0; at = body.indexOf(label, at + 1)) {
                mentions.addObject().put("surface", label).put("startOffset", at).put("endOffset", at + label.length());
            }
            value.putArray("aliases");
            jdbc.update("insert into analysis_graph_item(id,user_id,job_id,snapshot_id,kind,external_ref,value) values(?,?,?,?,'concept',?,cast(? as jsonb))",
                    UUID.randomUUID(), user, job, snapshot, "c:" + label, value.toString());
        }
    }

    private static List<String> fields(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.propertyNames().forEach(out::add);
        return out;
    }
}
