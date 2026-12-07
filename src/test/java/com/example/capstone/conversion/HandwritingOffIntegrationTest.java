package com.example.capstone.conversion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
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
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.worker.HandwritingWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AI 서버 호출 설정이 갖춰지지 않은 서버(#238 B3). 변환·예산·회사 식별자는 있고 AI 서버 주소도 가짜 서버를 가리키지만 분석 AI 스위치(capstone.ai.enabled)가 꺼져 있다.
 * 필기 변환 요청은 503이고 작업·사용량을 만들지 않으며, externalProvider가 없고, 실행 자리는 켜져 있어도 일하지 않아 AI로 나가는 요청이 0건이다.
 */
@SpringBootTest(properties = {"capstone.conversion.enabled=true", "capstone.conversion.worker-enabled=true", "capstone.conversion.poll-ms=200",
        "capstone.conversion.budget-microunits=1000", "capstone.conversion.currency=KRW", "capstone.conversion.cleanup-ms=3600000",
        "capstone.conversion.handwriting-provider=google", "capstone.conversion.handwriting-monthly-budget-microunits=1000",
        "capstone.conversion.handwriting-page-cost-microunits=10", "capstone.ai.client.service-token=" + FakeConversionAi.TOKEN})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class HandwritingOffIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final Path root = directory();
    static final FakeConversionAi ai = server();
    static Path directory() { try { return Files.createTempDirectory("conversion-handwriting-off-"); } catch (Exception e) { throw new IllegalStateException(e); } }
    static FakeConversionAi server() { try { return new FakeConversionAi(); } catch (Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void storage(DynamicPropertyRegistry registry) {
        registry.add("capstone.conversion.storage-root", root::toString);
        registry.add("capstone.conversion.validator-jar", () -> System.getProperty("capstone.test.validator-jar"));
        registry.add("capstone.ai.client.base-url", () -> ai.uri().toString());
    }
    @AfterAll static void cleanUp() throws Exception {
        ai.close();
        try (var files = Files.walk(root)) { for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }

    @Autowired ConversionService conversions;
    @Autowired HandwritingWorker worker;

    @Test void AI_호출_설정이_없으면_필기_요청은_503이고_실행_자리는_일하지_않는다() throws Exception {
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='convert_handwriting'");
        assertTrue(conversions.configured());
        assertFalse(conversions.handwritingReady());
        var upload = mvc.perform(MockMvcRequestBuilders.multipart("/api/source-files").file(new MockMultipartFile("file", "synthetic", "application/pdf",
                SyntheticPdf.pdf(List.of(SyntheticPdf.lines(1, "off"))))).header("Authorization", "Bearer " + bearer)).andExpect(status().isCreated());
        UUID file = UUID.fromString(json(upload).path("fileId").asString());
        var refused = json(call("POST", "/api/conversions", "{\"fileId\":\"" + file + "\",\"idempotencyKey\":\"hw\",\"handwritten\":true}").andExpect(status().isServiceUnavailable()));
        assertEquals("CONVERSION_UNAVAILABLE", refused.path("error").path("code").asString());
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_job", Integer.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_page_usage", Integer.class));
        var usage = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals(List.of("usedPages", "pendingPages", "limitPages", "resetAt"), List.copyOf(usage.propertyNames()));

        // 켜져 있던 때 만든 필기 작업이 남아 있어도(행을 직접 넣는다) 실행 자리는 꺼내지 않는다
        UUID job = UUID.randomUUID();
        jdbc.update("insert into conversion_job(id,user_id,file_id,idempotency_key,status,engine_revision,handwritten,trace_id,usage_period,reserved_pages,deadline) "
                + "values (?,?,?,'left','queued','handwriting-pages-1',true,gen_random_uuid(),date_trunc('month', now() at time zone 'Asia/Seoul')::date,0,clock_timestamp()+interval '30 minutes')", job, userId, file);
        assertFalse(worker.runOne());
        Thread.sleep(1000); // 예약 실행(poll 200ms)이 몇 번 돌 시간
        assertEquals("queued", jdbc.queryForObject("select status from conversion_job where id=?", String.class, job));
        assertTrue(ai.received.isEmpty(), "AI로 나가는 요청이 없다");
        // 글자 층 변환은 그대로 받는다(같은 파일의 진행 중 작업과 길이 달라 409인 것은 판정 6)
        jdbc.update("update conversion_job set status='cancelled' where id=?", job);
        var plain = json(call("POST", "/api/conversions", "{\"fileId\":\"" + file + "\",\"idempotencyKey\":\"plain\"}").andExpect(status().isAccepted()));
        assertEquals(List.of("id", "fileId", "status", "conversionRevision", "resultRevision", "errorCode"), List.copyOf(plain.propertyNames()));
        // 켜 둔 글자 층 worker가 이 작업을 끝낼 때까지 기다린다. 시험이 끝난 뒤 worker가 원본을 읽으며 저장소 폴더를 다시 만들지 않게 한다.
        String status = "queued";
        for (int i = 0; i < 100 && List.of("queued", "running").contains(status); i++) {
            Thread.sleep(100);
            status = jdbc.queryForObject("select status from conversion_job where idempotency_key='plain' and user_id=?", String.class, userId);
        }
        assertFalse(List.of("queued", "running").contains(status), status);
    }
}
