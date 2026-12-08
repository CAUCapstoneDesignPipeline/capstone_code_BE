package com.example.capstone.conversion;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 식별자·쪽당 비용·예산이 있어도 변환이 꺼진 서버는 externalProvider를 주지 않는다. */
@SpringBootTest(properties = {"capstone.conversion.handwriting-provider=google", "capstone.conversion.handwriting-monthly-budget-microunits=10",
        "capstone.conversion.handwriting-page-cost-microunits=3", "capstone.conversion.monthly-page-limit=7"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ConversionUsageProviderOffIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Test void 변환이_꺼진_서버는_외부_회사를_주지_않는다() throws Exception {
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='convert_handwriting'");
        var body = json(call("GET", "/api/conversion-usage", null).andExpect(status().isOk()));
        assertEquals(List.of("usedPages", "pendingPages", "limitPages", "resetAt"), List.copyOf(body.propertyNames()));
        assertEquals(7, body.path("limitPages").asInt());
    }
}
