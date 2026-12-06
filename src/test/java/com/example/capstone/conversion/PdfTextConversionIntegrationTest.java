package com.example.capstone.conversion;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.worker.ConversionWorker;
import com.example.capstone.conversion.worker.PdfTextConverter;
import com.example.capstone.support.ApiIntegrationSupport;
import static com.example.capstone.conversion.SyntheticPdf.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 올리기 → 변환 → 확인 → 노트 만들기를 실제 PDF 엔진으로 돈다. 지어낸 글로 테스트 안에서 만든 PDF만 쓴다. */
@SpringBootTest(properties = {"capstone.conversion.enabled=true", "capstone.conversion.worker-enabled=false", "capstone.conversion.budget-microunits=1000",
        "capstone.conversion.currency=KRW", "capstone.conversion.call-seconds=30", "capstone.conversion.cleanup-ms=3600000"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class PdfTextConversionIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final Path root = directory();

    static Path directory() { try { return Files.createTempDirectory("conversion-pdf-text-"); } catch (Exception e) { throw new IllegalStateException(e); } }

    @DynamicPropertySource static void storage(DynamicPropertyRegistry registry) {
        registry.add("capstone.conversion.storage-root", root::toString);
        registry.add("capstone.conversion.validator-jar", () -> System.getProperty("capstone.test.validator-jar"));
    }

    @AfterAll static void deleteFiles() throws Exception {
        try (var files = Files.walk(root)) { for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }

    @Autowired ConversionWorker worker;
    @Autowired ConversionService service;
    @Autowired org.springframework.beans.factory.ObjectProvider<com.example.capstone.conversion.worker.DocumentConverter> engines;

    ResultActions upload(byte[] bytes, String type) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.multipart("/api/source-files").file(new MockMultipartFile("file", "synthetic", type, bytes)).header("Authorization", "Bearer " + bearer));
    }

    UUID file(byte[] bytes, String type) throws Exception {
        return UUID.fromString(json(upload(bytes, type).andExpect(status().isCreated())).path("fileId").asString());
    }

    UUID convert(UUID file, String key) throws Exception {
        var payload = mapper.createObjectNode().put("fileId", file.toString()).put("idempotencyKey", key);
        UUID job = UUID.fromString(json(call("POST", "/api/conversions", payload.toString()).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(worker.runOne());
        return job;
    }

    JsonNode job(UUID job) throws Exception { return json(call("GET", "/api/conversions/" + job, null).andExpect(status().isOk())); }

    JsonNode result(UUID job) throws Exception { return json(call("GET", "/api/conversions/" + job + "/result", null).andExpect(status().isOk())); }

    ObjectNode confirmation(JsonNode result, String key, String title, String body) {
        return mapper.createObjectNode().put("expectedResultRevision", result.path("resultRevision").asInt()).put("idempotencyKey", key).put("title", title)
                .putNull("topicId").put("markdown", body).put("expectedMarkdownSha256", AiResponseValidator.hash(body));
    }

    @Test void onlyTheOneEngineIsRegisteredAndTheServerReportsConversionEnabled() throws Exception {
        assertInstanceOf(PdfTextConverter.class, engines.getObject());
        assertTrue(service.configured());
        assertEquals("true", json(call("GET", "/api/features", null).andExpect(status().isOk())).path("conversionEnabled").toString());
    }

    @Test void textPagesBecomeANoteWithPageNumbersKeptInMappings() throws Exception {
        UUID file = file(pdf(List.of(lines(1, "network"), "", lines(1, "storage"))), "application/pdf");
        UUID job = convert(file, "pdf-flow");
        assertEquals("succeeded", job(job).path("status").asString());
        var result = result(job);
        String markdown = result.path("markdown").asString();
        assertEquals(List.of("converted", "unreadable", "converted"), List.of(result.path("pages").get(0).path("status").asString(), result.path("pages").get(1).path("status").asString(), result.path("pages").get(2).path("status").asString()));
        assertEquals("NO_TEXT", result.path("pages").get(1).path("errorCode").asString());
        assertTrue(markdown.contains("synthetic network") && markdown.contains("synthetic storage"));

        var confirmed = json(call("POST", "/api/conversions/" + job + "/confirm", confirmation(result, "pdf-confirm", "합성 PDF", markdown).toString()).andExpect(status().isCreated()));
        assertEquals("verified", confirmed.path("mappingStatus").asString());
        assertEquals(markdown, json(call("GET", "/api/notes/" + confirmed.path("noteId").asString(), null).andExpect(status().isOk())).path("body").asString());
        var stored = mapper.readTree(jdbc.queryForObject("select mappings::text from conversion_confirmation where job_id=?", String.class, job));
        assertEquals(List.of(1, 3), List.of(stored.get(0).path("page").asInt(), stored.get(1).path("page").asInt()));
        assertEquals(stored.get(1).path("quote").asString(), markdown.substring(stored.get(1).path("startOffset").asInt(), stored.get(1).path("endOffset").asInt()));
        assertNull(json(call("GET", "/api/notes/" + confirmed.path("noteId").asString(), null)).path("source").asString(null));
    }

    @Test void editedTextIsConfirmedAsUnverified() throws Exception {
        UUID job = convert(file(pdf(List.of(lines(1, "edited"))), "application/pdf"), "pdf-edit");
        var result = result(job);
        var confirmed = json(call("POST", "/api/conversions/" + job + "/confirm", confirmation(result, "pdf-edit-confirm", "고친 PDF", result.path("markdown").asString() + "\n직접 덧붙인 문장").toString()).andExpect(status().isCreated()));
        assertEquals("unverified", confirmed.path("mappingStatus").asString());
        assertEquals("unverified", jdbc.queryForObject("select mapping_status from conversion_confirmation where job_id=?", String.class, job));
    }

    @Test void filesWithoutReadableTextFailWithNoTextAndCannotBeConfirmed() throws Exception {
        var files = List.of(file(pdf(List.of("", "")), "application/pdf"), file(pdf(List.of(solid(30), solid(30))), "application/pdf"), file(UploadValidationTest.png(), "image/png"));
        int n = 0;
        for (UUID file : files) {
            UUID job = convert(file, "no-text-" + n++);
            var state = job(job);
            assertEquals("failed", state.path("status").asString());
            assertEquals("NO_TEXT", state.path("errorCode").asString());
            assertTrue(state.path("resultRevision").isNull());
            call("GET", "/api/conversions/" + job + "/result", null).andExpect(status().isConflict());
            call("POST", "/api/conversions/" + job + "/confirm", mapper.createObjectNode().put("expectedResultRevision", 1).put("idempotencyKey", "none-" + n).put("title", "없음")
                    .putNull("topicId").put("markdown", "x").put("expectedMarkdownSha256", AiResponseValidator.hash("x")).toString()).andExpect(status().isConflict());
        }
        assertEquals(0, jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId));
    }

    @Test void textOverTheLimitKeepsEarlierPagesAndFailsTheRest() throws Exception {
        UUID job = convert(file(pdf(List.of(lines(80, "one"), lines(80, "two"), lines(80, "three"))), "application/pdf"), "pdf-limit");
        assertEquals("succeeded", job(job).path("status").asString());
        var result = result(job);
        assertEquals("TEXT_LIMIT", result.path("pages").get(2).path("errorCode").asString());
        assertEquals("failed", result.path("pages").get(2).path("status").asString());
        String markdown = result.path("markdown").asString();
        assertTrue(markdown.codePointCount(0, markdown.length()) <= 50_000 && !markdown.contains("synthetic three"));
        call("POST", "/api/conversions/" + job + "/confirm", confirmation(result, "pdf-limit-confirm", "부분 PDF", markdown).toString()).andExpect(status().isCreated());

        UUID whole = convert(file(pdf(List.of(lines(200, "huge"))), "application/pdf"), "pdf-huge");
        assertEquals("failed", job(whole).path("status").asString());
        assertEquals("TEXT_LIMIT", job(whole).path("errorCode").asString());
    }

    @Test void passwordProtectedFilesAreRejectedAtUpload() throws Exception {
        var permission = new AccessPermission();
        long before = jdbc.queryForObject("select count(*) from source_file where user_id=?", Long.class, userId);
        upload(pdf(List.of(lines(1, "locked")), new StandardProtectionPolicy("owner", "user", permission)), "application/pdf").andExpect(status().isUnsupportedMediaType());
        upload(pdf(List.of(lines(1, "locked")), new StandardProtectionPolicy("owner", "", permission)), "application/pdf").andExpect(status().isUnsupportedMediaType());
        assertEquals(before, jdbc.queryForObject("select count(*) from source_file where user_id=?", Long.class, userId));
    }

    @Test void aStoredFileWhoseBytesChangedFailsTheJobWithoutResult() throws Exception {
        UUID file = file(pdf(List.of(lines(1, "swap"))), "application/pdf");
        // 저장소의 바이트가 바뀌면 해시 검사가 먼저 막는다. 엔진까지 오는 암호 파일은 엔진이 따로 거절한다(단위 테스트).
        UUID key = jdbc.queryForObject("select object_key from source_file where id=?", UUID.class, file);
        Files.writeString(root.resolve(key.toString()), "tampered");
        UUID job = convert(file, "tampered");
        assertEquals("failed", job(job).path("status").asString());
        assertNotEquals("NO_TEXT", job(job).path("errorCode").asString());
    }
}
