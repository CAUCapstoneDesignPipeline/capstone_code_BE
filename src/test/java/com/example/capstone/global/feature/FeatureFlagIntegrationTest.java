package com.example.capstone.global.feature;

import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 기능 플래그(설계서 5장): 저장·조회·변경과 graph_v2가 꺼졌을 때 GET /graph/bridges의 404. */
@SpringBootTest(properties = {"capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class FeatureFlagIntegrationTest extends ApiIntegrationSupport {
    private static final String FLAG = "/api/developer/features/graph_v2";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    String developer;
    AppUser developerUser;

    @BeforeEach
    void reset() {
        jdbc.update("update feature_flag set enabled=false,updated_by=null,updated_at=now(),"
                + "audience=case when key='analogy' then 'developers' else 'all' end");
        developerUser = users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now()));
        developer = tokens.issue(developerUser.getId());
    }

    @Test
    void 기본값은_꺼짐이고_연결_조회는_404다() throws Exception {
        call("GET", "/api/features", null).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.graphV2Enabled").value(false))
                .andExpect(jsonPath("$.graphV2StarfieldEnabled").value(false))
                .andExpect(jsonPath("$.graphV2SandEnabled").value(false));
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.error.message").value("사용할 수 없는 기능입니다."));

        JsonNode list = json(call("GET", "/api/developer/features", null, developer).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")));
        assertEquals(4, list.path("features").size());
        JsonNode analogy = list.path("features").get(0);
        assertEquals("analogy", analogy.path("key").asString());
        assertFalse(analogy.path("enabled").asBoolean(true));
        assertEquals("graph_v2_sand", list.path("features").get(2).path("key").asString());
        assertFalse(list.path("features").get(2).path("enabled").asBoolean(true));
        assertEquals("graph_v2_starfield", list.path("features").get(3).path("key").asString());
        assertFalse(list.path("features").get(3).path("enabled").asBoolean(true));
        JsonNode flag = list.path("features").get(1);
        assertEquals("graph_v2", flag.path("key").asString());
        assertFalse(flag.path("enabled").asBoolean(true));
        assertTrue(flag.has("updatedBy") && flag.path("updatedBy").isNull());
        Instant.parse(flag.path("updatedAt").asString());
    }

    @Test
    void 개발자가_켜면_다음_요청부터_모두에게_반영된다() throws Exception {
        JsonNode changed = json(call("PUT", FLAG, "{\"enabled\":true}", developer).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")));
        assertEquals("graph_v2", changed.path("key").asString());
        assertTrue(changed.path("enabled").asBoolean());
        assertEquals(developerUser.getId().toString(), changed.path("updatedBy").path("id").asString());
        assertEquals("dev@example.com", changed.path("updatedBy").path("email").asString());
        Instant first = Instant.parse(changed.path("updatedAt").asString());
        assertEquals(developerUser.getId(), jdbc.queryForObject("select updated_by from feature_flag where key='graph_v2'", java.util.UUID.class));

        call("GET", "/api/features", null).andExpect(jsonPath("$.graphV2Enabled").value(true));
        call("GET", "/api/features", null, otherBearer).andExpect(jsonPath("$.graphV2Enabled").value(true));
        call("GET", "/api/graph/bridges", null).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        JsonNode listed = flag(json(call("GET", "/api/developer/features", null, developer)), "graph_v2");
        assertEquals(changed, listed);

        // 같은 값으로 다시 보내도 200이고 시각을 새로 기록한다.
        JsonNode again = json(call("PUT", FLAG, "{\"enabled\":true}", developer).andExpect(status().isOk()));
        assertFalse(Instant.parse(again.path("updatedAt").asString()).isBefore(first));

        call("PUT", FLAG, "{\"enabled\":false}", developer).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        call("GET", "/api/features", null).andExpect(jsonPath("$.graphV2Enabled").value(false));
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound());
    }

    @Test
    void 별_무리_플래그는_v2와_따로_켜고_끈다() throws Exception {
        String starfield = "/api/developer/features/graph_v2_starfield";
        call("PUT", starfield, "{\"enabled\":true}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value("graph_v2_starfield")).andExpect(jsonPath("$.enabled").value(true));
        call("GET", "/api/features", null, otherBearer).andExpect(jsonPath("$.graphV2Enabled").value(false))
                .andExpect(jsonPath("$.graphV2StarfieldEnabled").value(true));
        // 별 무리만 켜서는 연결 조회가 열리지 않는다
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound());

        call("PUT", FLAG, "{\"enabled\":true}", developer).andExpect(status().isOk());
        call("PUT", starfield, "{\"enabled\":false}", developer).andExpect(status().isOk());
        call("GET", "/api/features", null).andExpect(jsonPath("$.graphV2Enabled").value(true))
                .andExpect(jsonPath("$.graphV2StarfieldEnabled").value(false));
        call("GET", "/api/graph/bridges", null).andExpect(status().isOk());
    }

    @Test
    void 모래알_플래그는_v2_별_무리와_따로_켜고_끈다() throws Exception {
        String sand = "/api/developer/features/graph_v2_sand";
        call("PUT", sand, "{\"enabled\":true}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value("graph_v2_sand")).andExpect(jsonPath("$.enabled").value(true));
        call("GET", "/api/features", null, otherBearer).andExpect(jsonPath("$.graphV2Enabled").value(false))
                .andExpect(jsonPath("$.graphV2StarfieldEnabled").value(false))
                .andExpect(jsonPath("$.graphV2SandEnabled").value(true));
        // 모래알만 켜서는 연결 조회가 열리지 않는다
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound());

        call("PUT", "/api/developer/features/graph_v2_starfield", "{\"enabled\":true}", developer)
                .andExpect(status().isOk());
        call("PUT", sand, "{\"enabled\":false}", developer).andExpect(status().isOk());
        call("GET", "/api/features", null).andExpect(jsonPath("$.graphV2StarfieldEnabled").value(true))
                .andExpect(jsonPath("$.graphV2SandEnabled").value(false));
    }

    @Test
    void 개발자가_아니면_입력이_틀려도_403이다() throws Exception {
        for (String body : new String[] {"{\"enabled\":true}", "{\"enabled\":\"yes\"}", "{broken", null}) {
            call("PUT", FLAG, body).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        }
        call("PUT", "/api/developer/features/missing", "{\"enabled\":true}").andExpect(status().isForbidden());
        call("GET", "/api/developer/features", null).andExpect(status().isForbidden());
        call("GET", "/api/features", null).andExpect(jsonPath("$.graphV2Enabled").value(false));
        assertNull(jdbc.queryForObject("select updated_by from feature_flag where key='graph_v2'", java.util.UUID.class));
    }

    @Test
    void enabled가_없거나_boolean이_아니면_400_없는_key는_404다() throws Exception {
        for (String body : new String[] {"{}", "{\"enabled\":\"true\"}", "{\"enabled\":1}", "{\"enabled\":null}", "[true]", "true",
                "{\"enabled\":true,\"extra\":1}", "{broken", "", null}) {
            call("PUT", FLAG, body, developer).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("enabled"));
        }
        call("PUT", "/api/developer/features/no_such_flag", "{\"enabled\":true}", developer).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND")).andExpect(jsonPath("$.error.message").value("없는 기능입니다."));
        call("PUT", "/api/developer/features/Bad-Key", "{\"enabled\":true}", developer).andExpect(status().isNotFound());
        call("GET", "/api/features", null).andExpect(jsonPath("$.graphV2Enabled").value(false));
    }

    @Test
    void 로그인하지_않으면_401이다() throws Exception {
        mvc.perform(MockMvcRequestBuilders.get("/api/features")).andExpect(status().isUnauthorized());
        mvc.perform(MockMvcRequestBuilders.get("/api/graph/bridges")).andExpect(status().isUnauthorized());
    }

    @Test
    void 바꾼_계정이_지워지면_updatedBy는_null이다() throws Exception {
        call("PUT", FLAG, "{\"enabled\":true}", developer).andExpect(status().isOk());
        AppUser second = users.saveAndFlush(new AppUser("dev@example.com", "개발자2", Instant.now()));
        jdbc.update("delete from app_user where id=?", developerUser.getId());
        JsonNode flag = flag(json(call("GET", "/api/developer/features", null, tokens.issue(second.getId()))), "graph_v2");
        assertTrue(flag.path("enabled").asBoolean());
        assertTrue(flag.path("updatedBy").isNull());
    }

    private JsonNode flag(JsonNode list, String key) {
        for (JsonNode flag : list.path("features")) {
            if (key.equals(flag.path("key").asString())) {
                return flag;
            }
        }
        throw new AssertionError("no flag " + key);
    }
}
