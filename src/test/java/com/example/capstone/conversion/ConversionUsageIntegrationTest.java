package com.example.capstone.conversion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.conversion.repository.ConversionRepository;
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.service.ConversionUsageService;
import com.example.capstone.conversion.worker.DocumentConverter;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 필기 변환의 쪽 수 사용량과 서버 지출(#238, docs #73). 필기 작업은 아직 만들어지지 않으므로 작업 행은 SQL로 직접 만든다.
 * 한도 10쪽, 쪽당 추정 비용 3, 한 달 예산 10(호출 3번)이다. 시계는 시험이 정한다(Asia/Seoul 달 경계).
 */
@SpringBootTest(properties = {"capstone.conversion.enabled=true", "capstone.conversion.worker-enabled=false", "capstone.conversion.budget-microunits=1000",
        "capstone.conversion.currency=KRW", "capstone.conversion.cleanup-ms=3600000", "capstone.conversion.monthly-page-limit=10",
        "capstone.conversion.handwriting-provider=google", "capstone.conversion.handwriting-monthly-budget-microunits=10",
        "capstone.conversion.handwriting-page-cost-microunits=3", "capstone.developer.emails=dev@example.com",
        // 필기 변환을 받는 서버의 AI 서버 호출 설정. 이 시험은 실행 자리를 돌리지 않아 이 주소로 나가는 요청은 없다.
        "capstone.ai.enabled=true", "capstone.ai.execution.worker-enabled=false", "capstone.ai.client.base-url=http://127.0.0.1:9",
        "capstone.ai.client.service-token=synthetic-service-token-0001"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ConversionUsageIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final Path root = directory();
    static Path directory() { try { return Files.createTempDirectory("conversion-usage-"); } catch (Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void storage(DynamicPropertyRegistry p) {
        p.add("capstone.conversion.storage-root", root::toString);
        p.add("capstone.conversion.validator-jar", () -> System.getProperty("capstone.test.validator-jar"));
    }
    @AfterAll static void deleteFiles() throws Exception { try (var files = Files.walk(root)) { for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } }

    /** 시험이 정한 순간에 멈추는 시계. 정하지 않으면 실제 시각이다. 토큰도 같은 시계로 발급하고 검사하므로 시각을 옮긴 뒤에는 토큰을 다시 받는다. */
    static class TestClock extends Clock {
        volatile Instant fixed;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { Instant at = fixed; return at != null ? at : Instant.now(); }
    }
    static class Converter implements DocumentConverter {
        public String engineRevision() { return "synthetic-ocr-1"; }
        public byte[] convert(JsonNode request, java.io.InputStream source) { throw new UnsupportedOperationException(); }
    }
    @TestConfiguration static class Fixture {
        @Bean @Primary TestClock testClock() { return new TestClock(); }
        @Bean @Primary Converter converter() { return new Converter(); }
    }

    @Autowired TestClock clock;
    @Autowired ConversionUsageService usage;
    @Autowired ConversionService service;
    @Autowired ConversionRepository repository;
    @Autowired PlatformTransactionManager transactions;
    TransactionTemplate tx;

    @BeforeEach void setUp() {
        tx = new TransactionTemplate(transactions);
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='convert_handwriting'");
        at("2026-12-10T03:00:00Z");
    }
    @AfterEach void restore() { clock.fixed = null; }

    void at(String instant) { clock.fixed = Instant.parse(instant); bearer = tokens.issue(userId); otherBearer = tokens.issue(otherId); }
    void flagOn() { jdbc.update("update feature_flag set enabled=true, audience='all' where key='convert_handwriting'"); }
    UUID newUser() { return jdbc.queryForObject("insert into app_user(display_name) values ('사용자') returning id", UUID.class); }
    static LocalDate dec() { return LocalDate.of(2026, 12, 1); }

    UUID file(UUID user, int pages) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into source_file(id,user_id,object_key,media_type,content_sha256,byte_size,page_count) values(?,?,?,?,?,?,?)",
                id, user, UUID.randomUUID(), "application/pdf", "a".repeat(64), 1000, pages);
        return id;
    }
    /** 필기 변환 작업 행. 쪽은 실제 잡아 두기로 잡고 작업은 SQL로 만든다. */
    class Job {
        UUID id = UUID.randomUUID(), file, user, lease = UUID.randomUUID(), attempt = UUID.randomUUID();
        LocalDate period;
        int pages;
    }
    Job job(UUID user, int pages, String status, String deadline) {
        Job j = new Job();
        j.user = user; j.pages = pages; j.file = file(user, pages);
        j.period = tx.execute(s -> usage.reserve(user, pages));
        boolean running = status.equals("running");
        jdbc.update("insert into conversion_job(id,user_id,file_id,idempotency_key,status,engine_revision,handwritten,trace_id,usage_period,reserved_pages,"
                + "attempt,attempt_id,lease_token,lease_until,deadline) values (?,?,?,?,?,'synthetic-ocr-1',true,gen_random_uuid(),?,?,?,?,?,"
                + (running ? "clock_timestamp()+interval '1 minute'" : "null") + "," + deadline + ")",
                j.id, user, j.file, "k-" + j.id, status, Date.valueOf(j.period), pages, running ? 1 : 0, running ? j.attempt : null, running ? j.lease : null);
        return j;
    }
    static final String LATER = "clock_timestamp()+interval '5 minutes'";
    static final String PAST = "clock_timestamp()-interval '1 second'";
    String row(UUID user, LocalDate period) {
        var rows = jdbc.queryForList("select used_pages||':'||reserved_pages from conversion_page_usage where user_id=? and period=?", String.class, user, Date.valueOf(period));
        return rows.isEmpty() ? "-" : rows.getFirst();
    }
    String state(UUID job) { return jdbc.queryForObject("select status||':'||reserved_pages||':'||coalesce(counted_pages::text,'-') from conversion_job where id=?", String.class, job); }
    JsonNode finishResponse(int converted, int failed) {
        var out = mapper.createObjectNode(); var pages = out.putArray("pages"); int n = 1;
        for (int i = 0; i < converted; i++) pages.addObject().put("page", n++).put("status", "converted").put("route", "handwriting").putNull("errorCode");
        for (int i = 0; i < failed; i++) pages.addObject().put("page", n++).put("status", "failed").put("route", "handwriting").put("errorCode", "TIMEOUT");
        return out;
    }
    JsonNode attemptOf(Job j) { return mapper.createObjectNode().put("attemptId", j.attempt.toString()).put("conversionRevision", 1); }
    boolean reserveRaw(UUID user, int pages, int limit) { return Boolean.TRUE.equals(tx.execute(s -> repository.reservePages(user, dec(), pages, limit))); }
    ApiException reserveFails(UUID user, int pages) { return assertThrows(ApiException.class, () -> tx.execute(s -> usage.reserve(user, pages))); }

    // ---- 잡아 두기 ----

    @Test void 잡아_두기는_한도까지_받고_넘으면_409와_사용량을_준다() {
        UUID user = newUser();
        assertEquals(dec(), tx.execute(s -> usage.reserve(user, 4)));
        tx.execute(s -> usage.reserve(user, 6));
        assertEquals("0:10", row(user, dec()));
        ApiException over = reserveFails(user, 1);
        assertEquals(ErrorCode.CONVERSION_PAGE_LIMIT_EXCEEDED, over.errorCode());
        assertEquals(java.util.Map.of("usedPages", 0, "pendingPages", 10, "limitPages", 10, "requestedPages", 1, "resetAt", "2026-12-31T15:00:00Z"), over.details());
        assertEquals("0:10", row(user, dec()));
    }

    @Test void 줄이_없을_때도_한도를_넘는_쪽_수는_줄을_만들지_않는다() {
        UUID user = newUser();
        assertEquals(ErrorCode.CONVERSION_PAGE_LIMIT_EXCEEDED, reserveFails(user, 11).errorCode());
        assertEquals("-", row(user, dec()));
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_page_usage where user_id=?", Integer.class, user));
    }

    @Test void 쓴_쪽과_잡아_둔_쪽을_함께_따져_한도_안이면_받는다() {
        UUID user = newUser();
        jdbc.update("insert into conversion_page_usage(user_id,period,used_pages,reserved_pages) values (?,?,6,2)", user, Date.valueOf(dec()));
        assertEquals(ErrorCode.CONVERSION_PAGE_LIMIT_EXCEEDED, reserveFails(user, 3).errorCode());
        assertEquals("6:2", row(user, dec()));
        tx.execute(s -> usage.reserve(user, 2));
        assertEquals("6:4", row(user, dec()));
    }

    @Test void 같은_계정의_동시_잡아_두기가_한도를_넘지_않는다() throws Exception {
        for (int round = 0; round < 5; round++) {
            UUID user = newUser();
            int threads = 8;
            var barrier = new CyclicBarrier(threads);
            var pool = Executors.newFixedThreadPool(threads);
            try {
                List<Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    results.add(pool.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        try { tx.execute(s -> usage.reserve(user, 3)); return true; }
                        catch (ApiException rejected) { assertEquals(ErrorCode.CONVERSION_PAGE_LIMIT_EXCEEDED, rejected.errorCode()); return false; }
                    }));
                }
                int accepted = 0;
                for (var result : results) if (result.get(30, TimeUnit.SECONDS)) accepted++;
                assertEquals(3, accepted, "한도 10쪽에서 3쪽짜리는 세 건만 받는다");
                assertEquals("0:9", row(user, dec()));
            } finally { pool.shutdownNow(); }
        }
    }

    @Test void 한도가_0이면_막지_않고_세기만_한다() {
        UUID user = newUser();
        assertTrue(reserveRaw(user, 60, 0));
        assertTrue(reserveRaw(user, 60, 0));
        assertEquals("0:120", row(user, dec()));
    }

    @Test void 한도를_중간에_낮추면_새_요청만_막고_이미_잡은_쪽의_정산은_된다() {
        UUID user = newUser();
        Job running = job(user, 5, "queued", LATER);
        jdbc.update("update conversion_page_usage set used_pages=8 where user_id=?", user);
        assertEquals("8:5", row(user, dec()));
        assertFalse(reserveRaw(user, 1, 5), "쓴 8쪽이 새 한도 5를 넘는다");
        assertEquals("8:5", row(user, dec()));
        assertFalse(reserveRaw(user, 1, 13), "8+5+1이 13을 넘는다");
        assertTrue(reserveRaw(user, 1, 14));
        assertEquals("8:6", row(user, dec()));
        tx.executeWithoutResult(s -> repository.cancel(user, running.id));
        assertEquals("cancelled:0:0", state(running.id));
        assertEquals("8:1", row(user, dec()));
    }

    // ---- 달의 경계(Asia/Seoul) ----

    @Test void 달은_서울_시각_1일_0시에_바뀐다() {
        UUID user = newUser();
        at("2026-12-31T14:59:59Z");
        assertEquals(dec(), tx.execute(s -> usage.reserve(user, 10)));
        assertEquals(ErrorCode.CONVERSION_PAGE_LIMIT_EXCEEDED, reserveFails(user, 1).errorCode());
        at("2026-12-31T15:00:00Z");
        assertEquals(LocalDate.of(2027, 1, 1), tx.execute(s -> usage.reserve(user, 10)), "서울은 이미 1월 1일 0시다");
        assertEquals("0:10", row(user, dec()));
        assertEquals("0:10", row(user, LocalDate.of(2027, 1, 1)));
        assertEquals(Instant.parse("2027-01-31T15:00:00Z"), ConversionUsageService.resetAt(ConversionUsageService.periodOf(clock.instant())));
    }

    @Test void 달이_바뀐_뒤에_끝난_작업은_접수한_달의_사용량을_고친다() {
        UUID user = newUser();
        at("2026-12-31T14:59:59Z");
        Job december = job(user, 4, "running", LATER);
        at("2026-12-31T15:00:00Z");
        Job january = job(user, 3, "queued", LATER);
        assertEquals(LocalDate.of(2027, 1, 1), january.period);
        service.finish(user, december.id, december.lease, attemptOf(december), finishResponse(3, 1), null);
        assertEquals("3:0", row(user, dec()));
        assertEquals("0:3", row(user, LocalDate.of(2027, 1, 1)));
    }

    // ---- 정산을 거는 여섯 곳 ----

    @Test void 결과를_반영하면_성공한_쪽만_세고_나머지는_돌려준다_두_번_세지_않는다() {
        UUID user = newUser();
        Job j = job(user, 5, "running", LATER);
        assertEquals("0:5", row(user, j.period));
        service.finish(user, j.id, j.lease, attemptOf(j), finishResponse(3, 1), null);
        assertEquals("succeeded:0:3", state(j.id));
        assertEquals("3:0", row(user, j.period));
        service.finish(user, j.id, j.lease, attemptOf(j), finishResponse(5, 0), null);
        service.finish(user, j.id, j.lease, null, null, "TIMEOUT");
        assertEquals("succeeded:0:3", state(j.id));
        assertEquals("3:0", row(user, j.period));
        // 끝난 뒤에 취소하거나 원본을 지워도 센 쪽은 돌아오지 않는다
        service.deleteSource(user, j.file);
        assertEquals("cancelled:0:3", state(j.id));
        assertEquals("3:0", row(user, j.period));
    }

    @Test void 결과_없이_실패하면_센_쪽이_없고_잡아_둔_쪽을_돌려준다() {
        UUID user = newUser();
        Job j = job(user, 4, "running", LATER);
        service.finish(user, j.id, j.lease, null, null, "TIMEOUT");
        assertEquals("failed:0:0", state(j.id));
        assertEquals("0:0", row(user, j.period));
        service.finish(user, j.id, j.lease, null, null, "TIMEOUT");
        assertEquals("0:0", row(user, j.period));
    }

    @Test void 결과를_반영하려다_원본이_지워진_것을_보면_취소로_바꾸고_정산한다() {
        UUID user = newUser();
        Job j = job(user, 4, "running", LATER);
        jdbc.update("update source_file set deleted_at=clock_timestamp() where id=?", j.file);
        service.finish(user, j.id, j.lease, attemptOf(j), finishResponse(4, 0), null);
        assertEquals("cancelled:0:0", state(j.id));
        assertEquals("0:0", row(user, j.period));
    }

    @Test void 사용자가_취소하면_잡아_둔_쪽을_돌려주고_다시_취소해도_그대로다() {
        UUID user = newUser();
        Job j = job(user, 6, "queued", LATER);
        assertEquals("0:6", row(user, j.period));
        service.cancel(user, j.id);
        assertEquals("cancelled:0:0", state(j.id));
        assertEquals("0:0", row(user, j.period));
        service.cancel(user, j.id);
        assertEquals("0:0", row(user, j.period));
    }

    @Test void 원본을_지우면_진행_중인_작업이_함께_취소되며_정산한다() {
        UUID user = newUser();
        Job a = job(user, 3, "queued", LATER);
        UUID other = newUser();
        Job unrelated = job(other, 2, "queued", LATER);
        service.deleteSource(user, a.file);
        assertEquals("cancelled:0:0", state(a.id));
        assertEquals("0:0", row(user, a.period));
        service.deleteSource(user, a.file);
        assertEquals("0:0", row(user, a.period));
        assertEquals("queued:2:-", state(unrelated.id));
        assertEquals("0:2", row(other, unrelated.period));
    }

    @Test void 마감_지난_작업은_계정_단위로_끝내며_정산하고_다른_계정은_건드리지_않는다() {
        UUID user = newUser(), other = newUser();
        Job late = job(user, 4, "queued", PAST);
        Job alive = job(user, 2, "queued", LATER);
        Job foreign = job(other, 5, "queued", PAST);
        assertEquals("0:6", row(user, late.period));
        service.get(user, late.id);
        assertEquals("failed:0:0", state(late.id));
        assertEquals("queued:2:-", state(alive.id));
        assertEquals("0:2", row(user, late.period));
        assertEquals("queued:5:-", state(foreign.id));
        assertEquals("0:5", row(other, foreign.period));
        service.get(user, late.id);
        assertEquals("0:2", row(user, late.period));
    }

    @Test void 꺼낼_때의_일괄_TIMEOUT도_끝낸_작업마다_정산한다() {
        UUID a = newUser(), b = newUser();
        at("2026-11-30T14:59:59Z");
        Job november = job(a, 3, "queued", PAST);
        at("2026-12-10T03:00:00Z");
        Job first = job(a, 4, "queued", PAST);
        Job second = job(a, 2, "running", PAST);
        Job foreign = job(b, 5, "queued", PAST);
        Job alive = job(b, 1, "queued", LATER);
        assertEquals("0:6", row(a, dec()));
        service.claim(UUID.randomUUID());
        for (Job j : List.of(november, first, second, foreign)) assertEquals("failed:0:0", state(j.id));
        assertEquals("0:0", row(a, LocalDate.of(2026, 11, 1)));
        assertEquals("0:0", row(a, dec()));
        assertEquals("0:1", row(b, dec()), "마감이 남은 작업의 쪽만 남는다");
        assertEquals(1, jdbc.queryForObject("select reserved_pages from conversion_job where id=?", Integer.class, alive.id));
    }

    @Test void 정산은_잡아_둔_쪽이_없는_작업의_사용량_표를_건드리지_않는다() {
        UUID user = newUser();
        UUID file = file(user, 2);
        UUID job = UUID.randomUUID();
        jdbc.update("insert into conversion_job(id,user_id,file_id,idempotency_key,status,engine_revision) values (?,?,?,?,'queued','synthetic-ocr-1')", job, user, file, "text");
        service.cancel(user, job);
        service.deleteSource(user, file);
        assertEquals("cancelled:0:-", state(job));
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_page_usage where user_id=?", Integer.class, user));
    }

    // ---- 서버 전체 지출 ----

    @Test void 지출은_한_달_예산_안에서만_오르고_달이_바뀌면_새_줄이다() {
        // 예산 10, 쪽당 3: 세 번까지
        assertFalse(usage.budgetExhausted());
        for (int i = 0; i < 3; i++) assertTrue(usage.spendPageCall());
        assertFalse(usage.spendPageCall());
        assertEquals("3:9", jdbc.queryForObject("select page_calls||':'||cost_microunits from conversion_spend where period=?", String.class, Date.valueOf(dec())));
        assertTrue(usage.budgetExhausted());
        at("2026-12-31T15:00:00Z");
        assertFalse(usage.budgetExhausted());
        assertTrue(usage.spendPageCall());
        assertEquals("1:3", jdbc.queryForObject("select page_calls||':'||cost_microunits from conversion_spend where period=?", String.class, Date.valueOf(LocalDate.of(2027, 1, 1))));
    }

    @Test void 동시에_올려도_지출은_예산을_넘지_않는다() throws Exception {
        at("2027-03-10T03:00:00Z");
        int threads = 10;
        var barrier = new CyclicBarrier(threads);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) results.add(pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return usage.spendPageCall(); }));
            int sent = 0;
            for (var result : results) if (result.get(30, TimeUnit.SECONDS)) sent++;
            assertEquals(3, sent);
            assertEquals("3:9", jdbc.queryForObject("select page_calls||':'||cost_microunits from conversion_spend where period=?", String.class, Date.valueOf(LocalDate.of(2027, 3, 1))));
        } finally { pool.shutdownNow(); }
    }

    // ---- GET /api/conversion-usage ----

    @Test void 필기_변환이_꺼진_계정은_404다() throws Exception {
        call("GET", "/api/conversion-usage", null).andExpect(status().isNotFound());
        jdbc.update("update feature_flag set enabled=true, audience='developers' where key='convert_handwriting'");
        var response = call("GET", "/api/conversion-usage", null).andExpect(status().isNotFound());
        assertEquals("NOT_FOUND", json(response).path("error").path("code").asString());
        jdbc.update("update app_user set email='dev@example.com' where id=?", userId);
        call("GET", "/api/conversion-usage", null).andExpect(status().isOk());
        call("GET", "/api/conversion-usage", null, otherBearer).andExpect(status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/conversion-usage")).andExpect(status().isUnauthorized());
    }

    @Test void 이번_달_사용량과_한도_다음_달_시각과_외부_회사를_no_store로_준다() throws Exception {
        flagOn();
        var empty = call("GET", "/api/conversion-usage", null).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        assertEquals(mapper.readTree("{\"usedPages\":0,\"pendingPages\":0,\"limitPages\":10,\"resetAt\":\"2026-12-31T15:00:00Z\",\"externalProvider\":\"google\"}"), json(empty));
        Job j = job(userId, 5, "running", LATER);
        service.finish(userId, j.id, j.lease, attemptOf(j), finishResponse(2, 0), null);
        job(userId, 3, "queued", LATER);
        var body = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals(2, body.path("usedPages").asInt());
        assertEquals(3, body.path("pendingPages").asInt());
        assertEquals(java.util.List.of("usedPages", "pendingPages", "limitPages", "resetAt", "externalProvider"), List.copyOf(body.propertyNames()));
    }

    @Test void 다른_사용자의_사용량은_보이지_않는다() throws Exception {
        flagOn();
        job(otherId, 7, "queued", LATER);
        var mine = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals(0, mine.path("pendingPages").asInt());
        var theirs = json(call("GET", "/api/conversion-usage", null, otherBearer).andExpect(status().isOk()));
        assertEquals(7, theirs.path("pendingPages").asInt());
    }

    @Test void 답하기_전에_이_계정의_마감_지난_작업을_끝내고_잡아_둔_쪽을_돌려준다() throws Exception {
        flagOn();
        Job late = job(userId, 6, "queued", PAST);
        Job foreign = job(otherId, 4, "queued", PAST);
        var body = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals(0, body.path("pendingPages").asInt());
        assertEquals("failed:0:0", state(late.id));
        assertEquals("queued:4:-", state(foreign.id));
    }

    @Test void 달이_바뀌면_쓴_쪽과_잡아_둔_쪽을_0부터_다시_센다() throws Exception {
        flagOn();
        at("2026-12-31T14:59:59Z");
        Job j = job(userId, 5, "running", LATER);
        service.finish(userId, j.id, j.lease, attemptOf(j), finishResponse(5, 0), null);
        job(userId, 2, "queued", LATER);
        var december = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals("5/2/2026-12-31T15:00:00Z", december.path("usedPages").asInt() + "/" + december.path("pendingPages").asInt() + "/" + december.path("resetAt").asString());
        at("2026-12-31T15:00:00Z");
        var january = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals("0/0/2027-01-31T15:00:00Z", january.path("usedPages").asInt() + "/" + january.path("pendingPages").asInt() + "/" + january.path("resetAt").asString());
    }

    // ---- POST /api/conversions의 handwritten ----

    JsonNode startBody(UUID file, String key, String extra) throws Exception { return mapper.readTree("{\"fileId\":\"" + file + "\",\"idempotencyKey\":\"" + key + "\"" + extra + "}"); }
    String errorCode(org.springframework.test.web.servlet.ResultActions response) throws Exception { return json(response).path("error").path("code").asString(); }
    int jobs() { return jdbc.queryForObject("select count(*) from conversion_job where user_id=?", Integer.class, userId); }

    @Test void 필기_변환이_꺼진_계정의_handwritten_true는_400이고_작업을_만들지_않는다() throws Exception {
        UUID file = file(userId, 2);
        var response = call("POST", "/api/conversions", startBody(file, "off", ",\"handwritten\":true").toString()).andExpect(status().isBadRequest());
        var error = json(response).path("error");
        assertEquals("VALIDATION_FAILED", error.path("code").asString());
        assertEquals(mapper.readTree("{\"fields\":[{\"field\":\"handwritten\",\"reason\":\"invalid\"}]}"), error.path("details"));
        // 파일이 없어도 형식 판정이 먼저다
        call("POST", "/api/conversions", startBody(UUID.randomUUID(), "off2", ",\"handwritten\":true").toString()).andExpect(status().isBadRequest());
        assertEquals(0, jobs());
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_page_usage where user_id=?", Integer.class, userId));
    }

    @Test void handwritten_false나_없음은_지금과_같고_응답에_새_필드가_없다() throws Exception {
        UUID file = file(userId, 2);
        var plain = json(call("POST", "/api/conversions", startBody(file, "plain", "").toString()).andExpect(status().isAccepted()));
        assertEquals(List.of("id", "fileId", "status", "conversionRevision", "resultRevision", "errorCode"), List.copyOf(plain.propertyNames()));
        flagOn();
        UUID second = file(userId, 2);
        var explicit = json(call("POST", "/api/conversions", startBody(second, "explicit", ",\"handwritten\":false").toString()).andExpect(status().isAccepted()));
        assertEquals(List.of("id", "fileId", "status", "conversionRevision", "resultRevision", "errorCode"), List.copyOf(explicit.propertyNames()));
        assertEquals("false", jdbc.queryForObject("select handwritten::text from conversion_job where id=?", String.class, UUID.fromString(explicit.path("id").asString())));
        // 같은 멱등 키의 재전송
        assertEquals(plain, json(call("POST", "/api/conversions", startBody(file, "plain", ",\"handwritten\":false").toString()).andExpect(status().isAccepted())));
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_page_usage where user_id=?", Integer.class, userId), "글자 층 변환은 쪽 수 사용량과 무관하다");
    }

    @Test void 켜진_계정의_handwritten_true는_쪽을_잡아_두고_필기_작업을_만든다() throws Exception {
        flagOn();
        UUID file = file(userId, 2);
        var created = json(call("POST", "/api/conversions", startBody(file, "on", ",\"handwritten\":true").toString()).andExpect(status().isAccepted()));
        assertEquals(List.of("id", "fileId", "status", "conversionRevision", "resultRevision", "errorCode", "handwritten", "progress"), List.copyOf(created.propertyNames()));
        assertEquals(mapper.readTree("{\"totalPages\":2,\"finishedPages\":0}"), created.path("progress"));
        assertEquals(1, jobs());
        assertEquals("0:2", row(userId, dec()));
        UUID job = UUID.fromString(created.path("id").asString());
        assertEquals("2026-12-01:2:true", jdbc.queryForObject("select usage_period||':'||reserved_pages||':'||(trace_id is not null and trace_id<>id) from conversion_job where id=?", String.class, job));
        // 형식 다음은 파일이다
        assertEquals("NOT_FOUND", errorCode(call("POST", "/api/conversions", startBody(UUID.randomUUID(), "on2", ",\"handwritten\":true").toString()).andExpect(status().isNotFound())));
        // 같은 파일의 진행 중인 작업과 길이 다르면 409다
        assertEquals("CONVERSION_CONFLICT", errorCode(call("POST", "/api/conversions", startBody(file, "plain", "").toString()).andExpect(status().isConflict())));
    }

    @Test void handwritten의_형식이_틀리거나_모르는_필드가_있으면_400이다() throws Exception {
        flagOn();
        UUID file = file(userId, 1);
        for (String extra : List.of(",\"handwritten\":\"true\"", ",\"handwritten\":1", ",\"handwritten\":null", ",\"url\":\"x\"", ",\"handwritten\":true,\"url\":\"x\"")) {
            assertEquals("VALIDATION_FAILED", errorCode(call("POST", "/api/conversions", startBody(file, "bad", extra).toString()).andExpect(status().isBadRequest())), extra);
        }
        call("POST", "/api/conversions", "{\"fileId\":\"" + file + "\",\"handwritten\":false}").andExpect(status().isBadRequest());
        assertEquals(0, jobs());
    }

    // ---- 기존 변환은 사용량 표를 건드리지 않는다 ----

    @Test void 글자_층_변환의_취소와_만료는_사용량_표를_만들지_않는다() throws Exception {
        flagOn();
        UUID file = file(userId, 2);
        UUID job = UUID.fromString(json(call("POST", "/api/conversions", startBody(file, "text", "").toString()).andExpect(status().isAccepted())).path("id").asString());
        call("DELETE", "/api/conversions/" + job, null).andExpect(status().isNoContent());
        UUID second = file(userId, 2);
        UUID late = UUID.fromString(json(call("POST", "/api/conversions", startBody(second, "text2", "").toString()).andExpect(status().isAccepted())).path("id").asString());
        jdbc.update("update conversion_job set deadline=clock_timestamp()-interval '1 second' where id=?", late);
        assertEquals("failed", json(call("GET", "/api/conversions/" + late, null).andExpect(status().isOk())).path("status").asString());
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_page_usage where user_id=?", Integer.class, userId));
        assertNull(jdbc.queryForObject("select counted_pages from conversion_job where id=?", Integer.class, late));
    }

    // ---- 보강 ----

    @Test void 꺼낼_때의_일괄_TIMEOUT은_시도_두_번을_다_쓴_작업의_만료된_임대도_정산한다() {
        UUID user = newUser();
        Job spent = job(user, 4, "running", LATER);
        jdbc.update("update conversion_job set attempt=2, lease_until=clock_timestamp()-interval '1 second' where id=?", spent.id);
        Job leased = job(user, 3, "running", LATER);
        jdbc.update("update conversion_job set attempt=2 where id=?", leased.id);
        assertEquals("0:7", row(user, dec()));
        service.claim(UUID.randomUUID());
        assertEquals("failed:0:0", state(spent.id));
        assertEquals("TIMEOUT", jdbc.queryForObject("select error_code from conversion_job where id=?", String.class, spent.id));
        assertEquals("running:3:-", state(leased.id), "임대가 남은 작업은 건드리지 않는다");
        assertEquals("0:3", row(user, dec()));
    }

    @Test void 결과_반영과_취소가_겹쳐도_한_번만_정산한다() throws Exception {
        for (int round = 0; round < 10; round++) {
            UUID user = newUser();
            Job j = job(user, 5, "running", LATER);
            var barrier = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var finish = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); tx.executeWithoutResult(s -> repository.finish(j.id, j.lease, finishResponse(3, 2), null, 3)); return null; });
                var cancel = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); tx.executeWithoutResult(s -> repository.cancel(user, j.id)); return null; });
                finish.get(30, TimeUnit.SECONDS);
                cancel.get(30, TimeUnit.SECONDS);
            } finally { pool.shutdownNow(); }
            int counted = jdbc.queryForObject("select coalesce(counted_pages,-1) from conversion_job where id=?", Integer.class, j.id);
            assertTrue(counted == 3 || counted == 0, "센 쪽은 3(결과가 먼저)이거나 0(취소가 먼저)이다: " + counted);
            assertEquals(counted + ":0", row(user, j.period));
            assertTrue(state(j.id).startsWith("cancelled:0:") || state(j.id).startsWith("succeeded:0:"));
        }
    }

    @Test void 서비스의_결과_반영과_취소가_겹쳐도_한_번만_정산한다() throws Exception {
        for (int round = 0; round < 5; round++) {
            UUID user = newUser();
            Job j = job(user, 5, "running", LATER);
            var barrier = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var finish = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); service.finish(user, j.id, j.lease, attemptOf(j), finishResponse(3, 2), null); return null; });
                var cancel = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); service.cancel(user, j.id); return null; });
                finish.get(30, TimeUnit.SECONDS);
                cancel.get(30, TimeUnit.SECONDS);
            } finally { pool.shutdownNow(); }
            int counted = jdbc.queryForObject("select coalesce(counted_pages,-1) from conversion_job where id=?", Integer.class, j.id);
            assertEquals(counted + ":0", row(user, j.period));
            assertTrue(counted == 3 || counted == 0);
        }
    }

    // ---- 정산이 어긋났을 때의 경고 로그 ----

    ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> capture() {
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ConversionRepository.class)).addAppender(appender);
        return appender;
    }
    void release(ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ConversionRepository.class)).detachAppender(appender);
    }

    @Test void 사용량_줄이_없으면_경고를_남기고_작업은_끝낸다() {
        UUID user = newUser();
        Job j = job(user, 4, "queued", LATER);
        jdbc.update("delete from conversion_page_usage where user_id=?", user);
        var appender = capture();
        try {
            service.cancel(user, j.id);
            assertEquals("cancelled:0:0", state(j.id));
            var warnings = appender.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).map(e -> e.getFormattedMessage()).toList();
            assertEquals(1, warnings.size());
            assertTrue(warnings.getFirst().contains(j.id.toString()) && warnings.getFirst().contains("released=4"), warnings.getFirst());
            assertFalse(warnings.getFirst().contains(user.toString()), "사용자 id는 적지 않는다");
        } finally { release(appender); }
    }

    @Test void 잡아_둔_쪽이_돌려줄_쪽보다_적으면_0으로_맞추고_경고를_남긴다() {
        UUID user = newUser();
        Job j = job(user, 4, "queued", LATER);
        jdbc.update("update conversion_page_usage set reserved_pages=1 where user_id=?", user);
        var appender = capture();
        try {
            service.cancel(user, j.id);
            assertEquals("0:0", row(user, j.period));
            var warnings = appender.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).map(e -> e.getFormattedMessage()).toList();
            assertEquals(1, warnings.size());
            assertTrue(warnings.getFirst().contains(j.id.toString()) && warnings.getFirst().contains("released=4"), warnings.getFirst());
        } finally { release(appender); }
    }

    @Test void 정상_정산은_경고를_남기지_않는다() {
        UUID user = newUser();
        Job j = job(user, 4, "queued", LATER);
        var appender = capture();
        try {
            service.cancel(user, j.id);
            service.get(user, j.id);
            assertTrue(appender.list.stream().noneMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN));
        } finally { release(appender); }
    }

    @Test void 쪽_수가_1보다_작으면_잡아_두지_않는다() {
        UUID user = newUser();
        for (int pages : new int[] {0, -1}) {
            var failure = assertThrows(RuntimeException.class, () -> reserveRaw(user, pages, 10));
            assertTrue(failure instanceof IllegalArgumentException || failure.getCause() instanceof IllegalArgumentException, failure.toString());
        }
        assertEquals("-", row(user, dec()));
    }
}
