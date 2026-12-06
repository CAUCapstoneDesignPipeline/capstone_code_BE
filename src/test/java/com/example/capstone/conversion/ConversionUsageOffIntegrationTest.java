package com.example.capstone.conversion;

import java.time.Instant;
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
import com.example.capstone.conversion.service.ConversionUsageService;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 운영 기본값(변환 설정 꺼짐, 한도 0, 외부 회사 식별자 없음)에서 필기 변환 쪽의 응답.
 * 플래그가 꺼져 있으면 병합 전과 같고, 켜져 있어도 서버가 필기 변환을 받지 않는 상태(503)로 읽힌다.
 */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ConversionUsageOffIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired ConversionUsageService usage;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @BeforeEach void flagOff() { jdbc.update("update feature_flag set enabled=false, audience='developers' where key='convert_handwriting'"); }
    void flagOn() { jdbc.update("update feature_flag set enabled=true, audience='all' where key='convert_handwriting'"); }
    UUID file() {
        UUID file = UUID.randomUUID();
        jdbc.update("insert into source_file(id,user_id,object_key,media_type,content_sha256,byte_size,page_count) values(?,?,?,?,?,?,?)",
                file, userId, UUID.randomUUID(), "application/pdf", "a".repeat(64), 1000, 1);
        return file;
    }
    String body(UUID file, String key, String extra) { return "{\"fileId\":\"" + file + "\",\"idempotencyKey\":\"" + key + "\"" + extra + "}"; }

    @Test void 꺼진_계정의_사용량_조회는_404다() throws Exception {
        assertEquals("NOT_FOUND", json(call("GET", "/api/conversion-usage", null).andExpect(status().isNotFound())).path("error").path("code").asString());
    }

    @Test void 켜진_계정에는_한도_0과_외부_회사_없음으로_답한다() throws Exception {
        flagOn();
        var body = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")));
        assertEquals(List.of("usedPages", "pendingPages", "limitPages", "resetAt"), List.copyOf(body.propertyNames()));
        assertEquals(0, body.path("limitPages").asInt());
        Instant reset = Instant.parse(body.path("resetAt").asString());
        assertTrue(reset.isAfter(Instant.now()) && reset.atZone(ConversionUsageService.ZONE).getDayOfMonth() == 1 && reset.atZone(ConversionUsageService.ZONE).toLocalTime().toSecondOfDay() == 0);
    }

    @Test void 한도_0은_쪽을_막지_않고_사용량으로_센다() throws Exception {
        flagOn();
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(s -> { usage.reserve(userId, 60); usage.reserve(userId, 60); });
        var body = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals(120, body.path("pendingPages").asInt());
        assertEquals(0, body.path("usedPages").asInt());
    }

    @Test void handwritten_요청은_병합_전과_같은_순서로_끝난다() throws Exception {
        UUID file = file();
        // 꺼진 계정: true는 400, false나 없음은 변환이 갖춰지지 않은 서버의 503(지금과 같다)
        assertEquals("VALIDATION_FAILED", json(call("POST", "/api/conversions", body(file, "a", ",\"handwritten\":true")).andExpect(status().isBadRequest())).path("error").path("code").asString());
        assertEquals("CONVERSION_UNAVAILABLE", json(call("POST", "/api/conversions", body(file, "b", ",\"handwritten\":false")).andExpect(status().isServiceUnavailable())).path("error").path("code").asString());
        assertEquals("CONVERSION_UNAVAILABLE", json(call("POST", "/api/conversions", body(file, "c", "")).andExpect(status().isServiceUnavailable())).path("error").path("code").asString());
        // 켜진 계정: 필기의 길이 없는 서버의 503
        flagOn();
        assertEquals("CONVERSION_UNAVAILABLE", json(call("POST", "/api/conversions", body(file, "d", ",\"handwritten\":true")).andExpect(status().isServiceUnavailable())).path("error").path("code").asString());
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_job where user_id=?", Integer.class, userId));
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_page_usage where user_id=?", Integer.class, userId));
    }

    @Test void 기능_목록은_필기_변환_플래그만_따른다() throws Exception {
        assertFalse(json(call("GET", "/api/features", null).andExpect(status().isOk())).has("convertHandwritingEnabled"));
        flagOn();
        var features = json(call("GET", "/api/features", null).andExpect(status().isOk()));
        assertTrue(features.path("convertHandwritingEnabled").asBoolean());
        assertFalse(features.has("conversionEnabled"));
    }
}
