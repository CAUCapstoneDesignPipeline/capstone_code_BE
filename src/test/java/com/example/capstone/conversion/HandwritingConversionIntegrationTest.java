package com.example.capstone.conversion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.conversion.client.ConversionAiClient;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.config.HandwritingProperties;
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.service.HandwritingConversionService;
import com.example.capstone.conversion.worker.ConversionWorker;
import com.example.capstone.conversion.worker.HandwritingWorker;
import com.example.capstone.conversion.worker.PageRenderer;
import com.example.capstone.support.ApiIntegrationSupport;
import static com.example.capstone.conversion.FakeConversionAi.*;
import static com.example.capstone.conversion.SyntheticPdf.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 필기 변환을 끝까지 돈다(#238 B3): 지어낸 PDF를 올리고 → handwritten:true로 접수 → 실행 자리가 쪽을 따로 띄운 프로세스에서 그려 가짜 AI 서버로 보내고 →
 * 결과를 모아 → 정산한다. AI 서버는 {@link FakeConversionAi}이고 실제 모델을 부르지 않는다.
 * 한도는 계정당 한 달 10쪽, 쪽당 추정 비용 10, 서버 한 달 예산 1000(호출 100번), 작업 하나의 상한 1000(호출 100번)이다.
 */
@SpringBootTest(properties = {"capstone.conversion.enabled=true", "capstone.conversion.worker-enabled=false", "capstone.conversion.budget-microunits=1000",
        "capstone.conversion.currency=KRW", "capstone.conversion.cleanup-ms=3600000", "capstone.conversion.monthly-page-limit=10",
        "capstone.conversion.handwriting-provider=google", "capstone.conversion.handwriting-monthly-budget-microunits=1000",
        "capstone.conversion.handwriting-page-cost-microunits=10", "capstone.ai.enabled=true", "capstone.ai.execution.worker-enabled=false",
        "capstone.ai.client.service-token=" + FakeConversionAi.TOKEN})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class HandwritingConversionIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final Path root = directory();
    static final FakeConversionAi ai = server();

    static Path directory() { try { return Files.createTempDirectory("conversion-handwriting-"); } catch (Exception e) { throw new IllegalStateException(e); } }
    static FakeConversionAi server() { try { return new FakeConversionAi(); } catch (Exception e) { throw new IllegalStateException(e); } }

    @DynamicPropertySource static void storage(DynamicPropertyRegistry registry) {
        registry.add("capstone.conversion.storage-root", root::toString);
        registry.add("capstone.conversion.validator-jar", () -> System.getProperty("capstone.test.validator-jar"));
        registry.add("capstone.ai.client.base-url", () -> ai.uri().toString());
        registry.add("capstone.ai.runtime.suspension-file", suspension::toString);
    }
    /** 분석 AI의 중지 파일. 있으면 AI 호출이 막힌다. 평소에는 없다. */
    static final Path suspension = root.resolve("ai-suspended");

    @AfterAll static void cleanUp() throws Exception {
        ai.close();
        try (var files = Files.walk(root)) { for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }

    @Autowired HandwritingWorker worker;
    @Autowired ConversionWorker textWorker;
    @Autowired ConversionService conversions;
    @Autowired HandwritingConversionService handwriting;
    @Autowired com.example.capstone.conversion.service.PrivateSourceStorage storage;
    @Autowired PageRenderer renderer;
    @Autowired ConversionAiClient client;
    @Autowired ConversionProperties config;
    @Autowired HandwritingProperties handwritingConfig;

    @BeforeEach void setUp() {
        ai.reset();
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='convert_handwriting'");
        jdbc.update("delete from conversion_spend");
        try { Files.deleteIfExists(suspension); } catch (Exception e) { throw new IllegalStateException(e); }
        // 앞 시험이 남긴 진행 중 작업(다른 사용자)을 꺼내지 않도록 정리한다.
        jdbc.update("update conversion_job set status='cancelled', error_code='CANCELLED', reserved_pages=0, lease_token=null, lease_until=null where status in ('queued','running')");
    }

    // ---- 도구 ----

    UUID upload(byte[] bytes, String type, String token) throws Exception {
        var response = mvc.perform(MockMvcRequestBuilders.multipart("/api/source-files").file(new MockMultipartFile("file", "synthetic", type, bytes)).header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated());
        return UUID.fromString(json(response).path("fileId").asString());
    }
    UUID pdfFile(int pages) throws Exception {
        List<String> texts = new ArrayList<>();
        for (int i = 1; i <= pages; i++) texts.add(lines(2, "page" + i));
        return upload(pdf(texts), "application/pdf", bearer);
    }
    String body(UUID file, String key, boolean handwritten) { return "{\"fileId\":\"" + file + "\",\"idempotencyKey\":\"" + key + "\"" + (handwritten ? ",\"handwritten\":true" : "") + "}"; }
    JsonNode start(UUID file, String key) throws Exception { return json(call("POST", "/api/conversions", body(file, key, true)).andExpect(status().isAccepted())); }
    UUID startId(UUID file, String key) throws Exception { return UUID.fromString(start(file, key).path("id").asString()); }
    JsonNode job(UUID job) throws Exception { return json(call("GET", "/api/conversions/" + job, null).andExpect(status().isOk())); }
    JsonNode result(UUID job) throws Exception { return json(call("GET", "/api/conversions/" + job + "/result", null).andExpect(status().isOk())); }
    String errorCode(org.springframework.test.web.servlet.ResultActions response) throws Exception { return json(response).path("error").path("code").asString(); }
    String usage(UUID user) {
        var rows = jdbc.queryForList("select used_pages||':'||reserved_pages from conversion_page_usage where user_id=? order by period desc", String.class, user);
        return rows.isEmpty() ? "-" : rows.getFirst();
    }
    String settled(UUID job) { return jdbc.queryForObject("select status||':'||coalesce(error_code,'-')||':'||reserved_pages||':'||coalesce(counted_pages::text,'-')||':'||page_calls from conversion_job where id=?", String.class, job); }
    List<String> statuses(JsonNode result) { List<String> out = new ArrayList<>(); for (var p : result.path("pages")) out.add(p.path("page").asInt() + ":" + p.path("status").asString() + ":" + p.path("errorCode").asString("-")); return out; }
    long spent() { var rows = jdbc.queryForList("select cost_microunits from conversion_spend", Long.class); return rows.isEmpty() ? 0 : rows.getFirst(); }
    int jobs(UUID user) { return jdbc.queryForObject("select count(*) from conversion_job where user_id=?", Integer.class, user); }

    /** 남은 필기 작업 폴더. 작업이 끝나면(성공, 실패, 취소) 비어 있어야 한다. */
    List<String> workFolders() throws Exception {
        Path work = root.resolve("handwriting-work");
        if (!Files.exists(work)) return List.of();
        try (var children = Files.list(work)) { return children.map(p -> p.getFileName().toString()).toList(); }
    }

    /** 받은 요청을 쪽마다 센다. */
    long calls(int page) { return ai.received.stream().filter(r -> r.page() == page).count(); }

    HandwritingWorker worker(int callSeconds, Clock clock) {
        var shortCalls = new ConversionProperties(config.enabled(), config.storageRoot(), config.validatorJar(), config.validationSeconds(), callSeconds, false, config.budgetMicrounits(),
                config.currency(), config.monthlyPageLimit(), config.handwritingProvider(), config.handwritingMonthlyBudgetMicrounits(), config.handwritingPageCostMicrounits());
        return new HandwritingWorker(handwriting, conversions, shortCalls, handwritingConfig, storage, renderer, client, mapper, clock);
    }

    // ---- 끝까지 ----

    @Test void 정상_흐름은_쪽을_이어_붙이고_옮긴_쪽만_세며_내부_값을_내보내지_않는다() throws Exception {
        UUID file = pdfFile(3);
        var created = start(file, "normal");
        UUID job = UUID.fromString(created.path("id").asString());
        assertEquals(mapper.readTree("{\"totalPages\":3,\"finishedPages\":0}"), created.path("progress"));
        assertEquals("0:3", usage(userId));
        assertTrue(worker.runOne());

        var state = job(job);
        assertEquals("succeeded", state.path("status").asString());
        assertTrue(state.path("handwritten").asBoolean());
        assertEquals(mapper.readTree("{\"totalPages\":3,\"finishedPages\":3}"), state.path("progress"));
        var result = result(job);
        assertEquals("# 쪽 1\n\n큐는 FIFO 순서를 따른다. [읽지 못함]\n\n# 쪽 2\n\n큐는 FIFO 순서를 따른다. [읽지 못함]\n\n# 쪽 3\n\n큐는 FIFO 순서를 따른다. [읽지 못함]", result.path("markdown").asString());
        assertEquals(List.of("1:converted:-", "2:converted:-", "3:converted:-"), statuses(result));
        for (var p : result.path("pages")) assertEquals("handwriting", p.path("route").asString());
        assertEquals(3, result.path("mappings").size());
        for (var m : result.path("mappings")) {
            assertEquals("unverified", m.path("status").asString());
            assertEquals(mapper.readTree("[0,0,1,1]"), m.path("region"));
            assertEquals(m.path("quote").asString(), result.path("markdown").asString().substring(m.path("startOffset").asInt(), m.path("endOffset").asInt()));
        }
        assertEquals(mapper.readTree("{\"page\":2,\"reason\":\"흐림\",\"hint\":\"오른쪽 여백 2쪽\"}"), result.path("unknownRegions").get(1));
        assertEquals(30, result.path("costMicrounits").asLong());
        assertEquals("handwriting-pages-1", result.path("engineRevision").asString());
        assertEquals(job.toString(), result.path("jobId").asString());

        // 정산: 옮긴 쪽 3, 잡아 둔 쪽 0. 지출은 호출 3번 × 10
        assertEquals("succeeded:-:0:3:3", settled(job));
        assertEquals("3:0", usage(userId));
        assertEquals(30, spent());
        // 내부 값(추적 id, 쪽마다의 AI engineRevision, 토큰)은 결과와 작업 응답에 없고 작업의 다른 열에 있다
        String trace = jdbc.queryForObject("select trace_id::text from conversion_job where id=?", String.class, job);
        assertNotEquals(job.toString(), trace);
        for (String exposed : List.of(result.toString(), state.toString())) {
            assertFalse(exposed.contains(trace));
            assertFalse(exposed.contains(ENGINE));
            assertFalse(exposed.contains("inputTokens") || exposed.contains("1001"));
        }
        assertEquals("3006:600", jdbc.queryForObject("select input_tokens||':'||output_tokens from conversion_job where id=?", String.class, job));
        var revisions = mapper.readTree(jdbc.queryForObject("select page_engine_revisions::text from conversion_job where id=?", String.class, job));
        assertEquals(mapper.readTree("[{\"page\":1,\"engineRevision\":\"" + ENGINE + "\"},{\"page\":2,\"engineRevision\":\"" + ENGINE + "\"},{\"page\":3,\"engineRevision\":\"" + ENGINE + "\"}]"), revisions);

        // 나가는 요청: 쪽 이미지와 쪽 번호, 추적용 id만 싣는다. 사용자 id·원본 파일 id·저장 키·해시·공개 작업 id는 본문과 헤더 어디에도 없다
        var source = jdbc.queryForMap("select object_key::text as key, content_sha256 as hash from source_file where id=?", file);
        assertEquals(3, ai.received.size());
        for (var r : ai.received) {
            assertEquals(Set.of("context", "route", "image"), Set.copyOf(r.json().propertyNames()));
            assertEquals(Set.of("jobId", "attemptId", "pageCallId", "page"), Set.copyOf(r.json().path("context").propertyNames()));
            assertEquals(Set.of("mediaType", "data"), Set.copyOf(r.json().path("image").propertyNames()));
            assertEquals(trace, r.json().path("context").path("jobId").asString());
            String everything = new String(r.body(), java.nio.charset.StandardCharsets.UTF_8) + r.headers();
            for (String secret : List.of(userId.toString(), file.toString(), job.toString(), source.get("key").toString(), source.get("hash").toString(), root.toString()))
                assertFalse(everything.contains(secret), secret);
            assertEquals("Bearer " + TOKEN, r.header("Authorization"));
            assertEquals(r.json().path("context").path("pageCallId").asString(), r.header("Idempotency-Key"));
            assertEquals(r.json().path("context").path("attemptId").asString(), r.header("X-Attempt-Id"));
            assertEquals(AiResponseValidator.hash(new String(r.body(), java.nio.charset.StandardCharsets.UTF_8)), r.header("X-Input-SHA256"));
            assertEquals("image/png", r.json().path("image").path("mediaType").asString());
            var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(r.json().path("image").path("data").asString())));
            assertEquals(1240, image.getWidth(), "A4를 150DPI로 그린 크기");
            assertEquals(1754, image.getHeight(), 1);
        }
        assertEquals(List.of(1, 2, 3), ai.received.stream().map(Received::page).toList());
        // AI로 보낸 attemptId는 공개 결과의 attemptId와 다른 값이다
        for (var r : ai.received) assertNotEquals(result.path("attemptId").asString(), r.json().path("context").path("attemptId").asString());
        assertEquals(List.of(), workFolders(), "작업 폴더는 끝나면 지운다");
        assertFalse(Files.exists(root.resolve("handwriting-work").resolve("source")));

        // 확정: 고치지 않아도 unverified다
        var confirm = mapper.createObjectNode().put("expectedResultRevision", 1).put("idempotencyKey", "hw-confirm").put("title", "필기").putNull("topicId")
                .put("markdown", result.path("markdown").asString()).put("expectedMarkdownSha256", result.path("markdownSha256").asString());
        var confirmed = json(call("POST", "/api/conversions/" + job + "/confirm", confirm.toString()).andExpect(status().isCreated()));
        assertEquals("unverified", confirmed.path("mappingStatus").asString());
    }

    @Test void 다시_보낼_수_있는_오류는_같은_호출_id와_같은_본문으로_한_번_더_보낸다() throws Exception {
        AtomicInteger page2 = new AtomicInteger();
        ai.handler = r -> r.page() == 2 && page2.incrementAndGet() == 1 ? error(503, "SERVICE_UNAVAILABLE", 0) : normal(r);
        UUID job = startId(pdfFile(3), "retry");
        assertTrue(worker.runOne());
        assertEquals(List.of("1:converted:-", "2:converted:-", "3:converted:-"), statuses(result(job)));
        var second = ai.received.stream().filter(r -> r.page() == 2).toList();
        assertEquals(2, second.size());
        assertArrayEquals(second.get(0).body(), second.get(1).body());
        assertEquals(second.get(0).header("Idempotency-Key"), second.get(1).header("Idempotency-Key"));
        assertNotEquals(second.get(0).header("X-Request-Id"), second.get(1).header("X-Request-Id"));
        assertEquals("succeeded:-:0:3:4", settled(job));
        assertEquals(40, spent(), "다시 보낸 호출도 지출로 센다");
        assertEquals(40, result(job).path("costMicrounits").asLong());
    }

    @Test void 다시_보내도_실패한_쪽만_failed이고_나머지_쪽은_계속하며_옮긴_쪽만_센다() throws Exception {
        ai.handler = r -> r.page() == 2 ? error(500, "INTERNAL_ERROR", 0) : normal(r);
        UUID job = startId(pdfFile(3), "one-fails");
        assertTrue(worker.runOne());
        var result = result(job);
        assertEquals(List.of("1:converted:-", "2:failed:UNAVAILABLE", "3:converted:-"), statuses(result));
        assertEquals(2, calls(2));
        assertEquals(2, result.path("mappings").size());
        assertEquals("succeeded:-:0:2:4", settled(job));
        assertEquals("2:0", usage(userId));
    }

    @Test void 모든_쪽이_실패하면_작업이_실패이고_가장_앞선_실패_쪽의_값이며_한_쪽도_세지_않는다() throws Exception {
        ai.handler = r -> r.page() == 1 ? error(504, "MODEL_TIMEOUT", 0) : error(429, "AI_BUSY", 0);
        UUID job = startId(pdfFile(2), "all-fail");
        assertTrue(worker.runOne());
        var state = job(job);
        assertEquals("failed", state.path("status").asString());
        assertEquals("TIMEOUT", state.path("errorCode").asString());
        assertEquals(mapper.readTree("{\"totalPages\":2,\"finishedPages\":2}"), state.path("progress"));
        call("GET", "/api/conversions/" + job + "/result", null).andExpect(status().isConflict());
        assertEquals(4, ai.received.size(), "429·504는 쪽마다 두 번까지");
        assertEquals("failed:TIMEOUT:0:0:4", settled(job));
        assertEquals("0:0", usage(userId));
        assertEquals(List.of(), workFolders());
    }

    @Test void 쪽_실패는_오류_코드마다_한_줄이고_작업이_끝나면_요약_한_줄이다() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(HandwritingWorker.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start(); logger.addAppender(appender);
        try {
            ai.handler = r -> r.page() == 5 ? error(504, "MODEL_TIMEOUT", 0) : error(503, "SERVICE_UNAVAILABLE", 0);
            UUID job = startId(pdfFile(5), "logs");
            assertTrue(worker.runOne());
            var lines = appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
            var failures = lines.stream().filter(l -> l.startsWith("필기 변환 쪽 실패")).toList();
            assertEquals(List.of("필기 변환 쪽 실패: job=" + job + " code=TIMEOUT http=504 count=1 pages=[5]",
                    "필기 변환 쪽 실패: job=" + job + " code=UNAVAILABLE http=503 count=4 pages=[1, 2, 3, 4]"), failures);
            assertEquals(List.of("필기 변환 작업 끝: job=" + job + " result=failed:UNAVAILABLE converted=0 unreadable=0 failed=5 calls=10"),
                    lines.stream().filter(l -> l.startsWith("필기 변환 작업 끝")).toList());
            String trace = jdbc.queryForObject("select trace_id::text from conversion_job where id=?", String.class, job);
            assertTrue(lines.stream().noneMatch(l -> l.contains(trace) || l.contains(userId.toString())), "추적 id와 사용자 정보는 남기지 않는다");
        } finally { logger.detachAppender(appender); }
    }

    @Test void 모든_쪽이_빈_쪽이면_NO_TEXT다() throws Exception {
        ai.handler = r -> ok(r, "", true, "google");
        UUID job = startId(pdfFile(2), "blank");
        assertTrue(worker.runOne());
        assertEquals("failed:NO_TEXT:0:0:2", settled(job));
    }

    @Test void 옛_AI의_404는_다시_보내지_않고_남은_쪽도_보내지_않는다() throws Exception {
        ai.handler = r -> Reply.json(404, "{\"detail\":\"Not Found\"}");
        UUID job = startId(pdfFile(3), "old-ai");
        assertTrue(worker.runOne());
        assertEquals(1, ai.received.size());
        assertEquals("failed:UNAVAILABLE:0:0:1", settled(job));
    }

    @Test void 스키마에_맞지_않는_응답과_모델_출력_오류는_다시_보내지_않고_INVALID_OUTPUT이다() throws Exception {
        ai.handler = r -> switch (r.page()) {
            case 1 -> Reply.json(200, answer(r, "글", true, "google").put("extra", 1).toString());
            case 2 -> error(502, "INVALID_MODEL_OUTPUT");
            default -> normal(r);
        };
        UUID job = startId(pdfFile(3), "invalid");
        assertTrue(worker.runOne());
        assertEquals(List.of("1:failed:INVALID_OUTPUT", "2:failed:INVALID_OUTPUT", "3:converted:-"), statuses(result(job)));
        assertEquals(List.of(1L, 1L, 1L), List.of(calls(1), calls(2), calls(3)));
    }

    @Test void 응답의_모델_회사가_설정과_다르면_그_쪽의_글을_쓰지_않고_기록한다() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(HandwritingWorker.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start(); logger.addAppender(appender);
        try {
            ai.handler = r -> r.page() == 1 ? ok(r, "다른 회사의 글", true, "openai") : normal(r);
            UUID job = startId(pdfFile(2), "provider");
            assertTrue(worker.runOne());
            var result = result(job);
            assertEquals(List.of("1:failed:INVALID_OUTPUT", "2:converted:-"), statuses(result));
            assertFalse(result.path("markdown").asString().contains("다른 회사"));
            assertTrue(appender.list.stream().anyMatch(e -> e.getFormattedMessage().contains("actual=openai") && e.getFormattedMessage().contains("configured=google")));
            // 버린 쪽도 AI가 돌려준 토큰은 작업에 더한다(1001 + 1002)
            assertEquals("2003:400", jdbc.queryForObject("select input_tokens||':'||output_tokens from conversion_job where id=?", String.class, job));
        } finally { logger.detachAppender(appender); }
    }

    @Test void 쪽_호출이_제한_시간을_넘으면_끊고_다시_보내지_않으며_TIMEOUT이다() throws Exception {
        ai.handler = r -> r.page() == 1 ? new Reply(200, answer(r, "늦은 글", true, "google").toString(), java.util.Map.of(), 3000) : normal(r);
        UUID job = startId(pdfFile(2), "slow");
        assertTrue(worker(1, Clock.systemUTC()).runOne());
        assertEquals(List.of("1:failed:TIMEOUT", "2:converted:-"), statuses(result(job)));
        assertEquals(1, calls(1));
    }

    @Test void 마감_30초_전부터_새_쪽을_보내지_않고_옮긴_쪽으로_끝낸다() throws Exception {
        UUID job = startId(pdfFile(3), "deadline");
        // 첫 쪽을 받는 동안 마감을 25초 뒤로 당긴다. 실행 자리는 쪽 사이에 마감을 다시 읽고, 남은 시간이 30초보다 적으므로 새 쪽을 보내지 않는다.
        ai.handler = r -> { jdbc.update("update conversion_job set deadline=clock_timestamp()+interval '25 seconds' where id=?", job); return normal(r); };
        assertTrue(worker.runOne());
        assertEquals(1, ai.received.size());
        var result = result(job);
        assertEquals(List.of("1:converted:-", "2:failed:TIMEOUT", "3:failed:TIMEOUT"), statuses(result));
        assertEquals("succeeded:-:0:1:1", settled(job));
        assertEquals("1:0", usage(userId));
    }

    @Test void 처음_꺼낸_때부터_마감을_세고_다시_시도해도_바꾸지_않으며_처음_쪽부터_다시_한다() throws Exception {
        UUID job = startId(pdfFile(2), "resume");
        Instant queued = jdbc.queryForObject("select deadline from conversion_job where id=?", java.sql.Timestamp.class, job).toInstant();
        assertTrue(queued.isAfter(Instant.now().plusSeconds(1700)) && queued.isBefore(Instant.now().plusSeconds(1801)), "접수 때의 마감은 대기 상한이다");
        // 첫 시도: 꺼내고 시도를 시작한 뒤 죽은 것처럼 임대를 끝낸다
        UUID lease = UUID.randomUUID();
        var claimed = handwriting.claim(lease);
        assertEquals(job.toString(), claimed.path("id").asString());
        handwriting.attempt(userId, job, lease, UUID.randomUUID());
        var first = jdbc.queryForMap("select started_at, deadline from conversion_job where id=?", job);
        long seconds = Math.round(java.time.Duration.between(((java.sql.Timestamp) first.get("started_at")).toInstant(), ((java.sql.Timestamp) first.get("deadline")).toInstant()).toMillis() / 1000.0);
        assertEquals(300 + 60 * 2, seconds);
        jdbc.update("update conversion_job set lease_until=clock_timestamp()-interval '1 second', finished_pages=1 where id=?", job);
        // 글자 층 worker는 이 작업을 꺼내지 않는다
        assertNull(conversions.claim(UUID.randomUUID()));
        assertTrue(worker.runOne());
        var after = jdbc.queryForMap("select started_at, deadline, attempt, input_tokens from conversion_job where id=?", job);
        assertEquals(first.get("started_at"), after.get("started_at"));
        assertEquals(first.get("deadline"), after.get("deadline"));
        assertEquals(2, after.get("attempt"));
        assertNull(after.get("input_tokens"), "앞 시도의 토큰은 알 수 없다");
        assertEquals(List.of(1, 2), ai.received.stream().map(Received::page).toList());
        assertEquals("succeeded:-:0:2:2", settled(job));
        assertEquals(2, job(job).path("progress").path("finishedPages").asInt());
    }

    @Test void 쪽_사이에_취소되면_멈추고_결과를_쓰지_않으며_잡아_둔_쪽을_돌려준다() throws Exception {
        UUID job = startId(pdfFile(3), "cancel");
        ai.handler = r -> { conversions.cancel(userId, job); return normal(r); };
        assertTrue(worker.runOne());
        assertEquals(1, ai.received.size());
        assertEquals("cancelled:CANCELLED:0:0:1", settled(job));
        assertEquals("0:0", usage(userId));
        assertNull(jdbc.queryForObject("select result::text from conversion_job where id=?", String.class, job));
        assertEquals(List.of(), workFolders());
    }

    @Test void 달_예산을_다_쓰면_새_작업은_503이고_진행_중에_다_쓰면_남은_쪽은_UNAVAILABLE이다() throws Exception {
        UUID file = pdfFile(3);
        // 호출 하나만 더 보낼 수 있다
        jdbc.update("insert into conversion_spend(period,page_calls,cost_microunits) values (date_trunc('month', now() at time zone 'Asia/Seoul')::date, 99, 990)");
        UUID job = startId(file, "budget");
        assertTrue(worker.runOne());
        assertEquals(List.of("1:converted:-", "2:failed:UNAVAILABLE", "3:failed:UNAVAILABLE"), statuses(result(job)));
        assertEquals(1, ai.received.size());
        assertEquals(1000, spent());
        assertEquals("succeeded:-:0:1:1", settled(job));
        // 예산을 다 쓴 달의 새 필기 작업은 503이고 작업도 사용량도 만들지 않는다
        UUID next = pdfFile(1);
        assertEquals("CONVERSION_UNAVAILABLE", errorCode(call("POST", "/api/conversions", body(next, "budget-2", true)).andExpect(status().isServiceUnavailable())));
        assertEquals(1, jobs(userId));
        assertEquals("1:0", usage(userId));
        // 글자 층 변환은 그대로 받는다
        call("POST", "/api/conversions", body(next, "budget-text", false)).andExpect(status().isAccepted());
    }

    @Test void 작업_하나의_상한을_넘는_호출은_보내지_않는다() throws Exception {
        UUID job = startId(pdfFile(2), "job-cap");
        jdbc.update("update conversion_job set page_calls=99 where id=?", job);
        assertTrue(worker.runOne());
        assertEquals(List.of("1:converted:-", "2:failed:UNAVAILABLE"), statuses(result(job)));
        assertEquals(1000, result(job).path("costMicrounits").asLong());
    }

    @Test void 이어_붙인_글이_50000자를_넘으면_넘친_쪽부터_TEXT_LIMIT이고_남은_쪽을_보내지_않는다() throws Exception {
        ai.handler = r -> ok(r, "가".repeat(30_000), true, "google");
        UUID job = startId(pdfFile(3), "limit");
        assertTrue(worker.runOne());
        var result = result(job);
        assertEquals(List.of("1:converted:-", "2:failed:TEXT_LIMIT", "3:failed:TEXT_LIMIT"), statuses(result));
        assertEquals(30_000, result.path("markdown").asString().length());
        assertEquals(2, ai.received.size());
        assertEquals("succeeded:-:0:1:2", settled(job));
    }

    @Test void NFC가_아닌_글은_NFC로_맞춰_받는다() throws Exception {
        String decomposed = java.text.Normalizer.normalize("한글", java.text.Normalizer.Form.NFD);
        ai.handler = r -> ok(r, decomposed, false, "google");
        UUID job = startId(pdfFile(1), "nfc");
        assertTrue(worker.runOne());
        assertEquals("한글", result(job).path("markdown").asString());
        assertNull(jdbc.queryForObject("select input_tokens from conversion_job where id=?", Long.class, job), "토큰 수가 없는 답이 있으면 비운다");
    }

    @Test void 이미지_원본은_한_쪽으로_옮긴다() throws Exception {
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(200, 100, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png);
        UUID file = upload(png.toByteArray(), "image/png", bearer);
        UUID job = startId(file, "png");
        assertTrue(worker.runOne());
        assertEquals(1, ai.received.size());
        assertEquals("image/png", ai.received.getFirst().json().path("image").path("mediaType").asString());
        var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(ai.received.getFirst().json().path("image").path("data").asString())));
        assertEquals(200, image.getWidth(), "이미지 원본은 원본 크기에서 시작한다");
        assertEquals("succeeded:-:0:1:1", settled(job));
        // 한 변이 16픽셀보다 작은 이미지는 AI가 받지 않으므로 보내지 않고 그 쪽의 실패다
        ai.received.clear();
        UUID tiny = startId(upload(UploadValidationTest.png(), "image/png", bearer), "tiny");
        assertTrue(worker.runOne());
        assertTrue(ai.received.isEmpty());
        assertEquals("failed:CONVERSION_FAILED:0:0:0", settled(tiny));
    }

    @Test void 꺼내지_못한_채_대기_상한이_지나면_TIMEOUT이고_세지_않는다() throws Exception {
        UUID job = startId(pdfFile(2), "queue");
        jdbc.update("update conversion_job set deadline=clock_timestamp()-interval '1 second' where id=?", job);
        assertFalse(worker.runOne());
        assertEquals("failed:TIMEOUT:0:0:0", settled(job));
        assertEquals("0:0", usage(userId));
        assertTrue(ai.received.isEmpty());
    }

    @Test void 저장할_수_없는_문자가_든_쪽만_INVALID_OUTPUT이다() throws Exception {
        ai.handler = r -> switch (r.page()) {
            case 1 -> Reply.json(200, answer(r, "NUL", true, "google").toString().replace("NUL", "\\u0000"));
            case 2 -> Reply.json(200, answer(r, "[읽지 못함]", true, "google").toString().replace("오른쪽 여백", "\\ud800"));
            default -> normal(r);
        };
        UUID job = startId(pdfFile(3), "unstorable");
        assertTrue(worker.runOne());
        assertEquals(List.of("1:failed:INVALID_OUTPUT", "2:failed:INVALID_OUTPUT", "3:converted:-"), statuses(result(job)));
        assertEquals("succeeded:-:0:1:3", settled(job));
    }

    @Test void 분석_AI의_운영_차단_중에는_접수가_503이고_진행_중_작업의_남은_쪽은_UNAVAILABLE이다() throws Exception {
        UUID file = pdfFile(3);
        Files.createFile(suspension);
        assertEquals("CONVERSION_UNAVAILABLE", errorCode(call("POST", "/api/conversions", body(file, "suspended", true)).andExpect(status().isServiceUnavailable())));
        assertFalse(json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk())).has("externalProvider"));
        assertEquals(0, jobs(userId));
        Files.delete(suspension);
        UUID job = startId(file, "resumed");
        ai.handler = r -> { try { Files.createFile(suspension); } catch (Exception e) { throw new IllegalStateException(e); } return normal(r); };
        assertTrue(worker.runOne());
        assertEquals(1, ai.received.size());
        assertEquals(List.of("1:converted:-", "2:failed:UNAVAILABLE", "3:failed:UNAVAILABLE"), statuses(result(job)));
        assertEquals("succeeded:-:0:1:1", settled(job));
        assertFalse(worker.runOne(), "차단 중에는 새 작업을 꺼내지 않는다");
    }

    @Test void 남은_작업_폴더는_주기_정리가_오래된_것만_지우고_시작_정리는_모두_지운다() throws Exception {
        Path work = storage.workRoot();
        Path stale = Files.createDirectory(work.resolve("stale-job")), fresh = Files.createDirectory(work.resolve("fresh-job"));
        Files.write(stale.resolve("page.img"), new byte[]{1});
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(7200)));
        worker.sweepWorkFolders(false);
        assertEquals(List.of("fresh-job"), workFolders());
        worker.sweepWorkFolders(true);
        assertEquals(List.of(), workFolders());
        assertTrue(Files.isDirectory(work));
        assertFalse(Files.exists(fresh));
    }

    // ---- 글자 층과의 분리 ----

    @Test void 필기_작업이_큐에_있어도_글자_층_worker는_꺼내지_않고_글자_층_작업을_제때_끝낸다() throws Exception {
        UUID handwritten = startId(pdfFile(1), "queued-handwriting");
        UUID textFile = pdfFile(1);
        UUID text = UUID.fromString(json(call("POST", "/api/conversions", body(textFile, "text", false)).andExpect(status().isAccepted())).path("id").asString());
        var textJob = json(call("GET", "/api/conversions/" + text, null));
        assertEquals(List.of("id", "fileId", "status", "conversionRevision", "resultRevision", "errorCode"), List.copyOf(textJob.propertyNames()));
        Instant created = jdbc.queryForObject("select created_at from conversion_job where id=?", java.sql.Timestamp.class, text).toInstant();
        Instant deadline = jdbc.queryForObject("select deadline from conversion_job where id=?", java.sql.Timestamp.class, text).toInstant();
        assertEquals(300, Math.round(java.time.Duration.between(created, deadline).toMillis() / 1000.0), "글자 층 마감은 접수부터 5분 그대로");
        assertTrue(textWorker.runOne());
        assertEquals("succeeded", job(text).path("status").asString());
        assertFalse(textWorker.runOne(), "남은 것은 필기 작업뿐이다");
        assertEquals("queued", job(handwritten).path("status").asString());
        assertTrue(ai.received.isEmpty());
    }

    // ---- 판정 순서 ----

    @Test void 판정_순서_5_같은_멱등_키는_handwritten이_다르면_409이고_같으면_다시_잡지_않는다() throws Exception {
        UUID file = pdfFile(2);
        var first = start(file, "same-key");
        assertEquals("CONVERSION_CONFLICT", errorCode(call("POST", "/api/conversions", body(file, "same-key", false)).andExpect(status().isConflict())));
        // 한도와 예산을 다 써도 같은 키의 재전송은 앞 작업을 돌려준다
        jdbc.update("update conversion_page_usage set used_pages=10 where user_id=?", userId);
        jdbc.update("insert into conversion_spend(period,page_calls,cost_microunits) values (date_trunc('month', now() at time zone 'Asia/Seoul')::date, 100, 1000)");
        assertEquals(first, start(file, "same-key"));
        assertEquals("10:2", usage(userId));
        assertEquals(1, jobs(userId));
    }

    @Test void 판정_순서_6_진행_중인_같은_파일은_handwritten이_다르면_409이고_같으면_붙는다() throws Exception {
        UUID file = pdfFile(2);
        var first = start(file, "first");
        assertEquals("CONVERSION_CONFLICT", errorCode(call("POST", "/api/conversions", body(file, "text-key", false)).andExpect(status().isConflict())));
        jdbc.update("update conversion_page_usage set used_pages=10 where user_id=?", userId);
        assertEquals(first.path("id"), start(file, "second").path("id"));
        assertEquals("10:2", usage(userId));
        assertEquals(1, jobs(userId));
        // 글자 층 작업이 진행 중인 파일에 필기를 붙이려 해도 409다
        UUID textFile = pdfFile(1);
        call("POST", "/api/conversions", body(textFile, "plain", false)).andExpect(status().isAccepted());
        assertEquals("CONVERSION_CONFLICT", errorCode(call("POST", "/api/conversions", body(textFile, "hw-on-text", true)).andExpect(status().isConflict())));
    }

    @Test void 판정_순서_7은_8보다_먼저다_예산과_한도를_모두_넘으면_503() throws Exception {
        UUID file = pdfFile(2);
        jdbc.update("insert into conversion_page_usage(user_id,period,used_pages) values (?, date_trunc('month', now() at time zone 'Asia/Seoul')::date, 10)", userId);
        jdbc.update("insert into conversion_spend(period,page_calls,cost_microunits) values (date_trunc('month', now() at time zone 'Asia/Seoul')::date, 100, 1000)");
        assertEquals("CONVERSION_UNAVAILABLE", errorCode(call("POST", "/api/conversions", body(file, "both", true)).andExpect(status().isServiceUnavailable())));
        jdbc.update("delete from conversion_spend");
        try { Files.deleteIfExists(suspension); } catch (Exception e) { throw new IllegalStateException(e); }
        var limit = json(call("POST", "/api/conversions", body(file, "limit", true)).andExpect(status().isConflict()));
        assertEquals("CONVERSION_PAGE_LIMIT_EXCEEDED", limit.path("error").path("code").asString());
        assertEquals(2, limit.path("error").path("details").path("requestedPages").asInt());
        assertEquals(0, jobs(userId));
        assertEquals("10:0", usage(userId));
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_submission where user_id=?", Integer.class, userId));
    }

    @Test void 판정_순서_4_마감_지난_작업을_먼저_끝내_잡아_둔_쪽을_돌려준_뒤_한도를_따진다() throws Exception {
        UUID old = startId(pdfFile(5), "old");
        jdbc.update("update conversion_page_usage set used_pages=4 where user_id=?", userId);
        jdbc.update("update conversion_job set deadline=clock_timestamp()-interval '1 second' where id=?", old);
        // 4 + 5(잡아 둔 쪽) + 5 > 10 이지만 앞 작업을 먼저 끝내므로 받는다
        start(pdfFile(5), "new");
        assertEquals("4:5", usage(userId));
        assertEquals("failed:TIMEOUT:0:0:0", settled(old));
    }

    @Test void 판정_순서_1_2_형식과_파일이_먼저다() throws Exception {
        jdbc.update("update feature_flag set enabled=false where key='convert_handwriting'");
        assertEquals("VALIDATION_FAILED", errorCode(call("POST", "/api/conversions", body(UUID.randomUUID(), "off", true)).andExpect(status().isBadRequest())));
        jdbc.update("update feature_flag set enabled=true where key='convert_handwriting'");
        assertEquals("NOT_FOUND", errorCode(call("POST", "/api/conversions", body(UUID.randomUUID(), "missing", true)).andExpect(status().isNotFound())));
    }

    // ---- 다른 사용자 ----

    @Test void 다른_사용자의_작업과_결과와_사용량에_닿지_않는다() throws Exception {
        UUID job = startId(pdfFile(2), "mine");
        assertTrue(worker.runOne());
        call("GET", "/api/conversions/" + job, null, otherBearer).andExpect(status().isNotFound());
        call("GET", "/api/conversions/" + job + "/result", null, otherBearer).andExpect(status().isNotFound());
        call("DELETE", "/api/conversions/" + job, null, otherBearer).andExpect(status().isNotFound());
        UUID file = jdbc.queryForObject("select file_id from conversion_job where id=?", UUID.class, job);
        assertEquals("NOT_FOUND", errorCode(call("POST", "/api/conversions", body(file, "steal", true), otherBearer).andExpect(status().isNotFound())));
        var theirs = json(call("GET", "/api/conversion-usage", null, otherBearer).andExpect(status().isOk()));
        assertEquals(0, theirs.path("usedPages").asInt());
        assertEquals("2:0", usage(userId));
        assertEquals("-", usage(otherId));
        assertEquals("google", json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk())).path("externalProvider").asString());
    }
}
