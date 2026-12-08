package com.example.capstone.conversion;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.worker.ConversionWorker;
import com.example.capstone.conversion.worker.DocumentConverter;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 운영 기본값(capstone.conversion.enabled 꺼짐)에서는 PDF 엔진이 등록되지 않고 변환 응답이 이전과 같다. */
@SpringBootTest(properties = {"capstone.conversion.worker-enabled=true"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class PdfTextConversionOffIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired ApplicationContext context;
    @Autowired ConversionService service;
    @Autowired ConversionWorker worker;

    @Test void defaultServerHasNoEngineAndKeepsConversionClosed() throws Exception {
        assertTrue(context.getBeansOfType(DocumentConverter.class).isEmpty());
        assertFalse(service.configured());
        assertFalse(worker.runOne());
        assertFalse(json(call("GET", "/api/features", null).andExpect(status().isOk())).has("conversionEnabled"));

        UUID file = UUID.randomUUID();
        jdbc.update("insert into source_file(id,user_id,object_key,media_type,content_sha256,byte_size,page_count) values(?,?,?,?,?,?,?)",
                file, userId, UUID.randomUUID(), "application/pdf", "a".repeat(64), 1000, 1);
        var response = call("POST", "/api/conversions", mapper.createObjectNode().put("fileId", file.toString()).put("idempotencyKey", "off").toString()).andExpect(status().isServiceUnavailable());
        assertEquals("CONVERSION_UNAVAILABLE", json(response).path("error").path("code").asString());
        assertEquals(0, jdbc.queryForObject("select count(*) from conversion_job where user_id=?", Integer.class, userId));
    }
}
