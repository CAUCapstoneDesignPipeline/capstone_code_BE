package com.example.capstone.conversion;

import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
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
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.worker.HandwritingWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 운영과 같은 꺼진 상태(#238 B3): 파일 변환(capstone.conversion.enabled)은 꺼져 있고 분석 AI는 켜져 AI 서버 주소와 토큰이 있다.
 * worker 스케줄을 켜 두어도 필기 실행 자리는 아무 일도 하지 않고(남아 있는 필기 작업을 꺼내지 않는다) AI로 나가는 요청이 0건이다.
 */
@SpringBootTest(properties = {"capstone.conversion.worker-enabled=true", "capstone.conversion.poll-ms=200", "capstone.ai.enabled=true",
        "capstone.ai.execution.worker-enabled=false", "capstone.conversion.handwriting-provider=google",
        "capstone.conversion.handwriting-monthly-budget-microunits=1000", "capstone.conversion.handwriting-page-cost-microunits=10",
        "capstone.ai.client.service-token=" + FakeConversionAi.TOKEN})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class HandwritingConversionOffIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final FakeConversionAi ai = server();
    static FakeConversionAi server() { try { return new FakeConversionAi(); } catch (Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void client(DynamicPropertyRegistry registry) { registry.add("capstone.ai.client.base-url", () -> ai.uri().toString()); }
    @AfterAll static void stop() { ai.close(); }

    @Autowired ConversionService conversions;
    @Autowired HandwritingWorker worker;

    @Test void 변환이_꺼진_서버의_필기_실행_자리는_일하지_않고_나가는_요청이_없다() throws Exception {
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='convert_handwriting'");
        assertFalse(conversions.configured());
        assertFalse(conversions.handwritingReady());
        UUID file = UUID.randomUUID(), job = UUID.randomUUID();
        jdbc.update("insert into source_file(id,user_id,object_key,media_type,content_sha256,byte_size,page_count) values (?,?,gen_random_uuid(),'application/pdf',?,10,2)", file, userId, "a".repeat(64));
        jdbc.update("insert into conversion_job(id,user_id,file_id,idempotency_key,status,engine_revision,handwritten,trace_id,usage_period,reserved_pages,deadline) "
                + "values (?,?,?,'left','queued','handwriting-pages-1',true,gen_random_uuid(),date_trunc('month', now() at time zone 'Asia/Seoul')::date,0,clock_timestamp()+interval '30 minutes')", job, userId, file);
        assertFalse(worker.runOne());
        Thread.sleep(1000); // 예약 실행(poll 200ms)이 몇 번 돌 시간
        assertEquals("queued", jdbc.queryForObject("select status from conversion_job where id=?", String.class, job));
        assertTrue(ai.received.isEmpty(), "AI로 나가는 요청이 없다");
        // 필기 요청은 지금과 같이 파일 다음에 503이다
        var refused = json(call("POST", "/api/conversions", "{\"fileId\":\"" + file + "\",\"idempotencyKey\":\"hw\",\"handwritten\":true}").andExpect(status().isServiceUnavailable()));
        assertEquals("CONVERSION_UNAVAILABLE", refused.path("error").path("code").asString());
        assertFalse(json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk())).has("externalProvider"));
    }
}
