package com.example.capstone.analysis;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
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
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /analysis/batch의 확인 순서(#216, docs #63): 인증 → 플래그 → 입력 검증 → 노트 소유 → AI 사용 가능 여부. AI는 꺼진 서버다. */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalysisBatchApiIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @BeforeEach
    void flagsOff() {
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key in ('connections_home','folder_link')");
    }

    @Test
    void 두_플래그가_모두_꺼지면_본문이_틀려도_404다() throws Exception {
        UUID mine = note("내 노트", null, "본문");
        call("POST", "/api/analysis/batch", null).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        call("POST", "/api/analysis/batch", "not json").andExpect(status().isNotFound());
        call("POST", "/api/analysis/batch", "{\"noteIds\":[\"" + mine + "\"]}").andExpect(status().isNotFound());
        call("POST", "/api/analysis/batch", null, "invalid").andExpect(status().isUnauthorized());
    }

    @Test
    void 켜진_계정은_입력_검증_다음_노트_소유_다음_AI_사용_가능_여부를_본다() throws Exception {
        for (String key : new String[] {"connections_home", "folder_link"}) {
            jdbc.update("update feature_flag set enabled=(key=?), audience='all' where key in ('connections_home','folder_link')", key);
            UUID mine = note("내 노트 " + key, null, "본문");
            UUID foreign = UUID.fromString(json(call("POST", "/api/notes", "{\"title\":\"남의 노트 " + key + "\",\"body\":\"x\"}", otherBearer)
                    .andExpect(status().isCreated())).path("id").asString());
            for (String bad : new String[] {"not json", "[]", "{\"noteIds\":[]}", "{\"noteIds\":\"" + mine + "\"}", "{\"noteIds\":[\"not-a-uuid\"]}",
                    "{\"noteIds\":[\"" + mine + "\",\"" + mine + "\"]}", "{\"noteIds\":[\"" + mine + "\"],\"all\":true}"}) {
                call("POST", "/api/analysis/batch", bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
            }
            // 남의 노트나 없는 노트가 하나라도 있으면 AI가 꺼져 있어도 404이고 아무것도 접수하지 않는다.
            call("POST", "/api/analysis/batch", "{\"noteIds\":[\"" + mine + "\",\"" + foreign + "\"]}").andExpect(status().isNotFound());
            call("POST", "/api/analysis/batch", "{\"noteIds\":[\"" + UUID.randomUUID() + "\"]}").andExpect(status().isNotFound());
            call("POST", "/api/analysis/batch", "{\"noteIds\":[\"" + mine + "\"]}").andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("AI_UNAVAILABLE"));
            call("POST", "/api/analysis/batch", null).andExpect(status().isServiceUnavailable());
            call("POST", "/api/analysis/batch", "{}").andExpect(status().isServiceUnavailable());
        }
        assertThat(jdbc.queryForObject("select count(*) from analysis_job", Integer.class)).isZero();
    }

    @Test
    void 본문은_플래그를_본_뒤_작은_한도까지만_읽고_넘으면_400이다() throws Exception {
        StringBuilder ids = new StringBuilder("{\"noteIds\":[");
        for (int i = 0; i < 2_000; i++) ids.append(i == 0 ? "" : ",").append('"').append(UUID.randomUUID()).append('"');
        String huge = ids.append("]}").toString();
        assertThat(huge.length()).isGreaterThan(65_536);
        // 꺼진 계정은 본문을 읽지 않고 404다.
        call("POST", "/api/analysis/batch", huge).andExpect(status().isNotFound());
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='folder_link'");
        call("POST", "/api/analysis/batch", huge).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.details.fields[0].field").value("body"))
                .andExpect(jsonPath("$.error.details.fields[0].reason").value("too_large"));
        assertThat(jdbc.queryForObject("select count(*) from analysis_job", Integer.class)).isZero();
    }
}
