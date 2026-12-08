package com.example.capstone.conversion;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 변환이 꺼진 서버(운영의 지금 상태)에서 실제 Tomcat의 multipart 처리. 한도를 30MB로 올린 뒤에도 이 기능 전(파일 10MB, 요청 11MB)과 같다.
 * 남은 본문을 다 읽고 응답하도록 max-swallow-size를 풀어, 한도를 넘는 요청에도 연결이 끊기지 않고 응답을 받는다.
 */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"server.tomcat.max-swallow-size=-1"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class UploadSizeOffIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final String LIMIT="{\"error\":{\"code\":\"UPLOAD_LIMIT_EXCEEDED\",\"message\":\"파일 처리 한도를 초과했습니다.\"}}";
    @LocalServerPort int port;

    @Test void 변환이_꺼진_서버의_업로드는_이전처럼_10MB까지만_풀고_그_밖은_413이다() throws Exception {
        // 10MB 안은 풀린 뒤 저장소가 없어 503이다(이전과 같다)
        var inside=MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(new byte[10*1024*1024],"image/png"),bearer);
        assertEquals(503,inside.statusCode());
        assertEquals("CONVERSION_UNAVAILABLE",mapper.readTree(inside.body()).path("error").path("code").asString());
        // 파일이 10MB를 넘으면 413
        var file=MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(new byte[10*1024*1024+1],"image/png"),bearer);
        assertEquals(413,file.statusCode());
        assertEquals(LIMIT,file.body());
        // 요청이 11MB를 넘으면 풀기 전에 413
        var request=MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(new byte[11*1024*1024],"image/png"),bearer);
        assertEquals(413,request.statusCode());
        assertEquals(LIMIT,request.body());
        // 30MiB 경계의 파일도 413
        assertEquals(413,MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(new byte[31_457_280],"image/png"),bearer).statusCode());
        // 토큰이 없으면 크기와 무관하게 이전처럼 401
        assertEquals(401,MultipartHttp.post(port,"/api/source-files",MultipartHttp.body(new byte[12*1024*1024],"image/png"),null).statusCode());
        assertEquals(0,jdbc.queryForObject("select count(*) from source_file",Integer.class));
    }

    @Test void 업로드가_아닌_경로의_큰_multipart와_길이를_모르는_multipart는_풀기_전에_거절한다() throws Exception {
        var large=MultipartHttp.post(port,"/api/notes",MultipartHttp.body(new byte[11*1024*1024],"image/png"),bearer);
        assertEquals(413,large.statusCode());
        assertEquals(LIMIT,large.body());
        // 작은 multipart는 지금처럼 그 경로가 정한 응답이다
        assertEquals(415,MultipartHttp.post(port,"/api/notes",MultipartHttp.body(new byte[10],"image/png"),bearer).statusCode());
        var chunked=MultipartHttp.postChunked(port,"/api/notes",MultipartHttp.body(new byte[10],"image/png"),bearer);
        assertEquals(411,chunked.statusCode());
        assertEquals("VALIDATION_FAILED",mapper.readTree(chunked.body()).path("error").path("code").asString());
        assertEquals(411,MultipartHttp.postChunked(port,"/api/source-files",MultipartHttp.body(new byte[10],"image/png"),bearer).statusCode());
    }
}
