package com.example.capstone.conversion;

import java.nio.file.*;
import java.util.Comparator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;

/** 업로드를 받는 서버에서 실제 Tomcat의 multipart 처리. 업로드 경로만 30MiB(31,457,280바이트)까지 받고 내려받기는 흘려 보낸다. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"server.tomcat.max-swallow-size=-1","capstone.conversion.enabled=true",
        "capstone.conversion.worker-enabled=false","capstone.conversion.budget-microunits=1000","capstone.conversion.currency=KRW","capstone.conversion.validation-seconds=30"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class UploadSizeOnIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final Path root=directory();
    static Path directory() { try { return Files.createTempDirectory("conversion-size-"); } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void storage(DynamicPropertyRegistry p) { p.add("capstone.conversion.storage-root",root::toString);p.add("capstone.conversion.validator-jar",()->System.getProperty("capstone.test.validator-jar")); }
    @AfterAll static void deleteFiles() throws Exception { try(var files=Files.walk(root)) { for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p); } }
    @LocalServerPort int port;

    @Test void 업로드_경로는_30MiB까지_받고_내려받기는_같은_바이트를_흘려_보낸다() throws Exception {
        byte[] exact=UploadValidationTest.paddedPng(31_457_280);
        var created=MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(exact,"image/png"),bearer);
        assertEquals(201,created.statusCode(),created.body());
        String id=mapper.readTree(created.body()).path("fileId").asString();
        var download=MultipartHttp.get(port,"/api/source-files/"+id,bearer);
        assertEquals(200,download.statusCode());
        assertEquals("31457280",download.headers().firstValue("Content-Length").orElseThrow());
        assertArrayEquals(exact,download.body());

        // 한 바이트 넘으면 413이고 저장하지 않는다
        var over=MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(new byte[31_457_281],"image/png"),bearer);
        assertEquals(413,over.statusCode());
        assertEquals("UPLOAD_LIMIT_EXCEEDED",mapper.readTree(over.body()).path("error").path("code").asString());
        // 요청이 31MB를 넘으면 풀기 전에 413
        assertEquals(413,MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(new byte[31*1024*1024],"image/png"),bearer).statusCode());
        assertEquals(1,jdbc.queryForObject("select count(*) from source_file",Integer.class));
    }

    @Test void 업로드를_받는_서버에서도_다른_경로의_multipart는_11MB까지다() throws Exception {
        var large=MultipartHttp.post(port,"/api/notes",MultipartHttp.body(new byte[11*1024*1024],"image/png"),bearer);
        assertEquals(413,large.statusCode());
        assertEquals("UPLOAD_LIMIT_EXCEEDED",mapper.readTree(large.body()).path("error").path("code").asString());
        assertEquals(411,MultipartHttp.postChunked(port,"/api/notes",MultipartHttp.body(new byte[10],"image/png"),bearer).statusCode());
    }
}
