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
import org.springframework.beans.factory.annotation.Autowired;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 기능 플래그(설계서 5장): 저장·조회·변경과 graph_v2가 꺼졌을 때 GET /graph/bridges의 404.
 * analogy(docs #55)·reminder(docs #59)·connections_home·folder_link(docs #63)·login_tutorial(docs #71)·in_note_find·convert_handwriting(docs #73)의 세 단계(꺼짐·개발자 계정만·전체)와 audience 처리, 꺼진 계정의 GET /features가 이전과 같음.
 */
@SpringBootTest(properties = {"capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class FeatureFlagIntegrationTest extends ApiIntegrationSupport {
    private static final String FLAG = "/api/developer/features/graph_v2";
    private static final String ANALOGY = "/api/developer/features/analogy";
    private static final String REMINDER = "/api/developer/features/reminder";
    private static final String LOGIN_TUTORIAL = "/api/developer/features/login_tutorial";
    /** 이 기능을 더하기 전의 GET /features 응답(세 플래그가 모두 꺼졌을 때). */
    private static final String FEATURES_BEFORE = "{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false}";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired
    FeatureFlagService featureFlags;

    String developer;
    AppUser developerUser;

    @BeforeEach
    void reset() {
        jdbc.update("update feature_flag set enabled=false,updated_by=null,updated_at=now(),"
                + "audience=case when key in ('analogy','reminder','connections_home','folder_link','login_tutorial','in_note_find','convert_handwriting','link_cards') then 'developers' else 'all' end");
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
        assertEquals(11, list.path("features").size());
        JsonNode analogy = list.path("features").get(0);
        assertEquals("analogy", analogy.path("key").asString());
        assertFalse(analogy.path("enabled").asBoolean(true));
        assertEquals("developers", analogy.path("audience").asString());
        java.util.Map<Integer, String> scopedKeys = java.util.Map.of(1, "connections_home", 2, "convert_handwriting", 3, "folder_link",
                7, "in_note_find", 8, "link_cards", 9, "login_tutorial", 10, "reminder");
        for (var entry : scopedKeys.entrySet()) {
            JsonNode scoped = list.path("features").get(entry.getKey());
            assertEquals(entry.getValue(), scoped.path("key").asString());
            assertFalse(scoped.path("enabled").asBoolean(true));
            assertEquals("developers", scoped.path("audience").asString());
        }
        assertEquals("graph_v2_sand", list.path("features").get(5).path("key").asString());
        assertFalse(list.path("features").get(5).path("enabled").asBoolean(true));
        assertFalse(list.path("features").get(5).has("audience"));
        assertEquals("graph_v2_starfield", list.path("features").get(6).path("key").asString());
        assertFalse(list.path("features").get(6).path("enabled").asBoolean(true));
        JsonNode flag = list.path("features").get(4);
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

    @Test
    void 비슷한_개념_추천이_꺼져_있으면_모든_계정의_features가_이전과_글자_그대로_같다() throws Exception {
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

        // 꺼진 채로 audience만 all이 저장돼 있어도 켜지지 않는다
        jdbc.update("update feature_flag set audience='all' where key='analogy'");
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
    }

    @Test
    void 개발자_계정만_단계에서는_개발자_계정에만_analogyEnabled가_온다() throws Exception {
        call("PUT", ANALOGY, "{\"enabled\":true}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.audience").value("developers"));

        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,\"analogyEnabled\":true}",
                body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, bearer)));
        assertTrue(featureFlags.analogyEnabled(developerUser.getId()));
        assertFalse(featureFlags.analogyEnabled(otherId));
        assertFalse(featureFlags.analogyEnabled(java.util.UUID.randomUUID()));
    }

    @Test
    void 전체_단계에서는_모든_계정에_analogyEnabled가_온다() throws Exception {
        call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.audience").value("all"));
        call("GET", "/api/features", null, developer).andExpect(jsonPath("$.analogyEnabled").value(true));
        call("GET", "/api/features", null, otherBearer).andExpect(jsonPath("$.analogyEnabled").value(true))
                .andExpect(jsonPath("$.graphV2Enabled").value(false));
        assertTrue(featureFlags.analogyEnabled(otherId));
        // 다른 플래그는 analogy와 따로다
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound());
    }

    @Test
    void 켤_때_audience를_생략하면_저장된_값을_두고_끄면_developers로_되돌린다() throws Exception {
        call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(jsonPath("$.audience").value("all"));
        call("PUT", ANALOGY, "{\"enabled\":true}", developer).andExpect(status().isOk()).andExpect(jsonPath("$.audience").value("all"));
        assertEquals("all", storedAudience());

        call("PUT", ANALOGY, "{\"enabled\":false}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.audience").value("developers"));
        assertEquals("developers", storedAudience());
        // 한 번 전체로 넓혔다 끈 뒤 enabled만 보내면 개발자 계정만 단계다
        call("PUT", ANALOGY, "{\"enabled\":true}", developer).andExpect(jsonPath("$.audience").value("developers"));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

        // 끌 때 audience가 와도 developers로 저장한다
        call("PUT", ANALOGY, "{\"enabled\":false,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.audience").value("developers"));
        assertEquals("developers", storedAudience());
        assertFalse(featureFlags.analogyEnabled(developerUser.getId()));

        // 켜면서 developers를 보내면 그 값이다
        call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk());
        JsonNode narrowed = json(call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"developers\"}", developer)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")));
        assertEquals(java.util.List.of("key", "enabled", "audience", "updatedBy", "updatedAt"), fields(narrowed));
        assertEquals(developerUser.getId().toString(), narrowed.path("updatedBy").path("id").asString());
        assertEquals(narrowed, flag(json(call("GET", "/api/developer/features", null, developer)), "analogy"));
    }

    @Test
    void audience가_허용_값이_아니거나_analogy가_아닌_key에_보내면_400이다() throws Exception {
        for (String body : new String[] {"{\"enabled\":true,\"audience\":\"everyone\"}", "{\"enabled\":true,\"audience\":\"ALL\"}",
                "{\"enabled\":true,\"audience\":\"\"}", "{\"enabled\":true,\"audience\":null}", "{\"enabled\":true,\"audience\":1}",
                "{\"enabled\":false,\"audience\":[\"all\"]}"}) {
            call("PUT", ANALOGY, body, developer).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("audience"))
                    .andExpect(jsonPath("$.error.details.fields[0].reason").value("invalid"));
        }
        for (String key : new String[] {"graph_v2", "graph_v2_starfield", "graph_v2_sand"}) {
            for (String body : new String[] {"{\"enabled\":true,\"audience\":\"all\"}", "{\"enabled\":false,\"audience\":\"developers\"}"}) {
                call("PUT", "/api/developer/features/" + key, body, developer).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                        .andExpect(jsonPath("$.error.details.fields[0].field").value("audience"))
                        .andExpect(jsonPath("$.error.details.fields[0].reason").value("invalid"));
            }
        }
        // 없는 key는 audience가 있어도 다른 요청과 같게 404다
        for (String key : new String[] {"no_such_flag", "Bad-Key"}) {
            for (String body : new String[] {"{\"enabled\":true,\"audience\":\"all\"}", "{\"enabled\":false,\"audience\":\"everyone\"}"}) {
                call("PUT", "/api/developer/features/" + key, body, developer).andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.error.code").value("NOT_FOUND")).andExpect(jsonPath("$.error.message").value("없는 기능입니다."));
            }
        }
        // enabled가 틀리거나 다른 필드가 섞이면 지금처럼 enabled 오류다
        for (String body : new String[] {"{\"audience\":\"all\"}", "{\"enabled\":\"true\",\"audience\":\"all\"}",
                "{\"enabled\":true,\"audience\":\"all\",\"extra\":1}"}) {
            call("PUT", ANALOGY, body, developer).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("enabled"));
        }
        // 개발자가 아니면 입력과 상관없이 403이다
        call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"all\"}").andExpect(status().isForbidden());
        call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"everyone\"}").andExpect(status().isForbidden());

        assertEquals(0, jdbc.queryForObject("select count(*) from feature_flag where enabled or updated_by is not null", Integer.class));
        assertEquals("developers", storedAudience());
        assertEquals(java.util.List.of("all"), jdbc.queryForList("select distinct audience from feature_flag where key not in ('analogy','reminder','connections_home','folder_link','login_tutorial','in_note_find','convert_handwriting','link_cards')", String.class));
    }

    @Test
    void 알림이_꺼져_있으면_모든_계정의_features가_이전과_글자_그대로_같다() throws Exception {
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

        // 꺼진 채로 audience만 all이 저장돼 있어도 켜지지 않는다
        jdbc.update("update feature_flag set audience='all' where key='reminder'");
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertFalse(featureFlags.reminderEnabled(developerUser.getId()));
        assertFalse(featureFlags.reminderEnabled(otherId));
    }

    @Test
    void 알림의_개발자_계정만_단계에서는_개발자_계정에만_reminderEnabled가_온다() throws Exception {
        call("PUT", REMINDER, "{\"enabled\":true}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value("reminder")).andExpect(jsonPath("$.audience").value("developers"));

        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,\"reminderEnabled\":true}",
                body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, bearer)));
        assertTrue(featureFlags.reminderEnabled(developerUser.getId()));
        assertFalse(featureFlags.reminderEnabled(otherId));
        assertFalse(featureFlags.reminderEnabled(java.util.UUID.randomUUID()));
        // analogy와 따로다
        assertFalse(featureFlags.analogyEnabled(developerUser.getId()));
    }

    @Test
    void 알림의_전체_단계에서는_모든_계정에_reminderEnabled가_온다() throws Exception {
        call("PUT", REMINDER, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.audience").value("all"));
        call("GET", "/api/features", null, developer).andExpect(jsonPath("$.reminderEnabled").value(true));
        call("GET", "/api/features", null, otherBearer).andExpect(jsonPath("$.reminderEnabled").value(true))
                .andExpect(jsonPath("$.graphV2Enabled").value(false)).andExpect(jsonPath("$.analogyEnabled").doesNotExist());
        assertTrue(featureFlags.reminderEnabled(otherId));
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound());

        // analogy도 켜면 두 필드가 함께 온다
        call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk());
        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,"
                + "\"analogyEnabled\":true,\"reminderEnabled\":true}", body(call("GET", "/api/features", null, otherBearer)));
    }

    @Test
    void 알림도_개발자_API로_세_단계를_오가고_audience_규칙이_analogy와_같다() throws Exception {
        call("PUT", REMINDER, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(jsonPath("$.audience").value("all"));
        call("PUT", REMINDER, "{\"enabled\":true}", developer).andExpect(status().isOk()).andExpect(jsonPath("$.audience").value("all"));
        assertEquals("all", storedAudience("reminder"));

        // 끄면 developers로 되돌리고, 끌 때 audience가 와도 같다
        call("PUT", REMINDER, "{\"enabled\":false}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.audience").value("developers"));
        assertEquals("developers", storedAudience("reminder"));
        call("PUT", REMINDER, "{\"enabled\":true}", developer).andExpect(jsonPath("$.audience").value("developers"));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        call("PUT", REMINDER, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk());
        call("PUT", REMINDER, "{\"enabled\":false,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.audience").value("developers"));
        assertEquals("developers", storedAudience("reminder"));
        assertFalse(featureFlags.reminderEnabled(developerUser.getId()));

        JsonNode narrowed = json(call("PUT", REMINDER, "{\"enabled\":true,\"audience\":\"developers\"}", developer)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")));
        assertEquals(java.util.List.of("key", "enabled", "audience", "updatedBy", "updatedAt"), fields(narrowed));
        assertEquals(narrowed, flag(json(call("GET", "/api/developer/features", null, developer)), "reminder"));

        for (String body : new String[] {"{\"enabled\":true,\"audience\":\"everyone\"}", "{\"enabled\":true,\"audience\":\"ALL\"}",
                "{\"enabled\":true,\"audience\":null}", "{\"enabled\":false,\"audience\":[\"all\"]}"}) {
            call("PUT", REMINDER, body, developer).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("audience"))
                    .andExpect(jsonPath("$.error.details.fields[0].reason").value("invalid"));
        }
        call("PUT", REMINDER, "{\"audience\":\"all\"}", developer).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.details.fields[0].field").value("enabled"));
        call("PUT", REMINDER, "{\"enabled\":true,\"audience\":\"all\"}").andExpect(status().isForbidden());
        // 새 플래그가 생겨도 그 밖의 key에 audience를 보내면 400, 없는 key는 404다
        call("PUT", "/api/developer/features/graph_v2", "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isBadRequest());
        call("PUT", "/api/developer/features/no_such_flag", "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isNotFound());
        assertEquals("developers", storedAudience("analogy"));
    }

    @Test
    void 기존_세_플래그의_요청과_응답_모양은_그대로다() throws Exception {
        call("PUT", ANALOGY, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk());
        for (String key : new String[] {"graph_v2", "graph_v2_starfield", "graph_v2_sand"}) {
            JsonNode changed = json(call("PUT", "/api/developer/features/" + key, "{\"enabled\":true}", developer).andExpect(status().isOk()));
            assertEquals(java.util.List.of("key", "enabled", "updatedBy", "updatedAt"), fields(changed));
            assertEquals(changed, flag(json(call("GET", "/api/developer/features", null, developer)), key));
            changed = json(call("PUT", "/api/developer/features/" + key, "{\"enabled\":false}", developer).andExpect(status().isOk()));
            assertEquals(java.util.List.of("key", "enabled", "updatedBy", "updatedAt"), fields(changed));
        }
        jdbc.update("update feature_flag set updated_by=null where key='graph_v2_sand'");
        JsonNode untouched = flag(json(call("GET", "/api/developer/features", null, developer)), "graph_v2_sand");
        assertEquals(java.util.List.of("key", "enabled", "updatedBy", "updatedAt"), fields(untouched));
        assertTrue(untouched.path("updatedBy").isNull());
        assertEquals(java.util.List.of("all"), jdbc.queryForList("select distinct audience from feature_flag where key not in ('analogy','reminder','connections_home','folder_link','login_tutorial','in_note_find','convert_handwriting','link_cards')", String.class));
    }

    @Test
    void 연결한_노트의_두_플래그가_꺼져_있으면_모든_계정의_features가_이전과_글자_그대로_같다() throws Exception {
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

        // 꺼진 채로 audience만 all이 저장돼 있어도 켜지지 않는다
        jdbc.update("update feature_flag set audience='all' where key in ('connections_home','folder_link')");
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        for (java.util.UUID user : new java.util.UUID[] {developerUser.getId(), otherId}) {
            assertFalse(featureFlags.connectionsHomeEnabled(user));
            assertFalse(featureFlags.folderLinkEnabled(user));
        }
    }

    @Test
    void 연결한_노트의_두_플래그도_세_단계로_계정마다_필드가_온다() throws Exception {
        String[][] cases = {{"connections_home", "connectionsHomeEnabled"}, {"folder_link", "folderLinkEnabled"}};
        for (String[] each : cases) {
            String path = "/api/developer/features/" + each[0];
            String only = "{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,\"" + each[1] + "\":true}";

            // 개발자 계정만
            call("PUT", path, "{\"enabled\":true}", developer).andExpect(status().isOk())
                    .andExpect(jsonPath("$.key").value(each[0])).andExpect(jsonPath("$.audience").value("developers"));
            assertEquals(only, body(call("GET", "/api/features", null, developer)));
            assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

            // 전체
            call("PUT", path, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                    .andExpect(jsonPath("$.audience").value("all"));
            assertEquals(only, body(call("GET", "/api/features", null, developer)));
            assertEquals(only, body(call("GET", "/api/features", null, otherBearer)));
            call("PUT", path, "{\"enabled\":true}", developer).andExpect(jsonPath("$.audience").value("all"));

            // 꺼짐. audience는 developers로 되돌린다
            call("PUT", path, "{\"enabled\":false,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.audience").value("developers"));
            assertEquals("developers", storedAudience(each[0]));
            assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
            assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

            for (String bad : new String[] {"{\"enabled\":true,\"audience\":\"everyone\"}", "{\"enabled\":true,\"audience\":null}"}) {
                call("PUT", path, bad, developer).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error.details.fields[0].field").value("audience"));
            }
            call("PUT", path, "{\"enabled\":true}").andExpect(status().isForbidden());
        }

        // 둘은 서로, 그리고 다른 플래그와 따로다
        call("PUT", "/api/developer/features/connections_home", "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk());
        assertTrue(featureFlags.connectionsHomeEnabled(otherId));
        assertFalse(featureFlags.folderLinkEnabled(otherId));
        assertFalse(featureFlags.analogyEnabled(otherId));
        call("PUT", "/api/developer/features/folder_link", "{\"enabled\":true}", developer).andExpect(status().isOk());
        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,"
                + "\"connectionsHomeEnabled\":true,\"folderLinkEnabled\":true}", body(call("GET", "/api/features", null, developer)));
        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,"
                + "\"connectionsHomeEnabled\":true}", body(call("GET", "/api/features", null, otherBearer)));
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound());
    }

    @Test
    void 로그인_튜토리얼이_꺼져_있으면_모든_계정의_features가_이전과_글자_그대로_같다() throws Exception {
        assertEquals("developers", storedAudience("login_tutorial"));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, bearer)));
        call("GET", "/api/features", null, developer).andExpect(jsonPath("$.loginTutorialEnabled").doesNotExist());

        // 꺼진 채로 audience만 all이 저장돼 있어도 켜지지 않는다
        jdbc.update("update feature_flag set audience='all' where key='login_tutorial'");
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertFalse(featureFlags.loginTutorialEnabled(developerUser.getId()));
        assertFalse(featureFlags.loginTutorialEnabled(otherId));
    }

    @Test
    void 로그인_튜토리얼의_개발자_계정만_단계에서는_개발자_계정에만_loginTutorialEnabled가_온다() throws Exception {
        call("PUT", LOGIN_TUTORIAL, "{\"enabled\":true}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value("login_tutorial")).andExpect(jsonPath("$.audience").value("developers"));

        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,\"loginTutorialEnabled\":true}",
                body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, bearer)));
        assertTrue(featureFlags.loginTutorialEnabled(developerUser.getId()));
        assertFalse(featureFlags.loginTutorialEnabled(otherId));
        assertFalse(featureFlags.loginTutorialEnabled(java.util.UUID.randomUUID()));
        // 다른 플래그와 따로다
        assertFalse(featureFlags.analogyEnabled(developerUser.getId()));
        assertFalse(featureFlags.reminderEnabled(developerUser.getId()));
    }

    @Test
    void 로그인_튜토리얼의_전체_단계에서는_모든_계정에_loginTutorialEnabled가_온다() throws Exception {
        call("PUT", LOGIN_TUTORIAL, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.audience").value("all"));
        String only = "{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,\"loginTutorialEnabled\":true}";
        assertEquals(only, body(call("GET", "/api/features", null, developer)));
        assertEquals(only, body(call("GET", "/api/features", null, otherBearer)));
        assertEquals(only, body(call("GET", "/api/features", null, bearer)));
        assertTrue(featureFlags.loginTutorialEnabled(otherId));
        call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound());

        // 계정별 플래그를 모두 켜면 loginTutorialEnabled는 folderLinkEnabled 다음에 온다
        for (String key : new String[] {"analogy", "reminder", "connections_home", "folder_link"}) {
            call("PUT", "/api/developer/features/" + key, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk());
        }
        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,"
                + "\"analogyEnabled\":true,\"reminderEnabled\":true,\"connectionsHomeEnabled\":true,\"folderLinkEnabled\":true,"
                + "\"loginTutorialEnabled\":true}", body(call("GET", "/api/features", null, otherBearer)));
    }

    @Test
    void 로그인_튜토리얼도_개발자_API로_세_단계를_오가고_audience_규칙이_analogy와_같다() throws Exception {
        call("PUT", LOGIN_TUTORIAL, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(jsonPath("$.audience").value("all"));
        call("PUT", LOGIN_TUTORIAL, "{\"enabled\":true}", developer).andExpect(status().isOk()).andExpect(jsonPath("$.audience").value("all"));
        assertEquals("all", storedAudience("login_tutorial"));

        // 끄면 developers로 되돌리고, 끌 때 audience가 와도 같다
        call("PUT", LOGIN_TUTORIAL, "{\"enabled\":false,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.audience").value("developers"));
        assertEquals("developers", storedAudience("login_tutorial"));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        call("PUT", LOGIN_TUTORIAL, "{\"enabled\":true}", developer).andExpect(jsonPath("$.audience").value("developers"));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

        JsonNode narrowed = json(call("PUT", LOGIN_TUTORIAL, "{\"enabled\":true,\"audience\":\"developers\"}", developer)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")));
        assertEquals(java.util.List.of("key", "enabled", "audience", "updatedBy", "updatedAt"), fields(narrowed));
        assertEquals(narrowed, flag(json(call("GET", "/api/developer/features", null, developer)), "login_tutorial"));

        for (String body : new String[] {"{\"enabled\":true,\"audience\":\"everyone\"}", "{\"enabled\":true,\"audience\":\"ALL\"}",
                "{\"enabled\":true,\"audience\":null}", "{\"enabled\":false,\"audience\":[\"all\"]}"}) {
            call("PUT", LOGIN_TUTORIAL, body, developer).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("audience"))
                    .andExpect(jsonPath("$.error.details.fields[0].reason").value("invalid"));
        }
        call("PUT", LOGIN_TUTORIAL, "{\"enabled\":true,\"audience\":\"all\"}").andExpect(status().isForbidden());
        assertEquals("developers", storedAudience("analogy"));
        assertEquals("developers", storedAudience("reminder"));
    }

    /** 노트 안에서 찾기(in_note_find)와 필기 변환(convert_handwriting)의 플래그 키와 GET /features의 필드 이름. */
    private static final String[][] NOTE_FIND_AND_HANDWRITING = {{"in_note_find", "inNoteFindEnabled"}, {"convert_handwriting", "convertHandwritingEnabled"}};

    @Test
    void 노트_안에서_찾기와_필기_변환이_꺼져_있으면_모든_계정의_features가_이전과_글자_그대로_같다() throws Exception {
        for (String[] flag : NOTE_FIND_AND_HANDWRITING) {
            assertEquals("developers", storedAudience(flag[0]));
            assertFalse(flag(json(call("GET", "/api/developer/features", null, developer)), flag[0]).path("enabled").asBoolean(true));
            call("GET", "/api/features", null, developer).andExpect(jsonPath("$." + flag[1]).doesNotExist());
        }
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, bearer)));

        // 꺼진 채로 audience만 all이 저장돼 있어도 켜지지 않는다
        jdbc.update("update feature_flag set audience='all' where key in ('in_note_find','convert_handwriting')");
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
        assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
        assertFalse(featureFlags.inNoteFindEnabled(developerUser.getId()));
        assertFalse(featureFlags.convertHandwritingEnabled(otherId));
    }

    @Test
    void 노트_안에서_찾기와_필기_변환의_개발자_계정만_단계에서는_개발자_계정에만_그_필드가_온다() throws Exception {
        for (String[] flag : NOTE_FIND_AND_HANDWRITING) {
            call("PUT", "/api/developer/features/" + flag[0], "{\"enabled\":true}", developer).andExpect(status().isOk())
                    .andExpect(jsonPath("$.key").value(flag[0])).andExpect(jsonPath("$.audience").value("developers"));
            assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,\"" + flag[1] + "\":true}",
                    body(call("GET", "/api/features", null, developer)));
            assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));
            assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, bearer)));
            call("PUT", "/api/developer/features/" + flag[0], "{\"enabled\":false}", developer).andExpect(status().isOk());
        }
        call("PUT", "/api/developer/features/in_note_find", "{\"enabled\":true}", developer).andExpect(status().isOk());
        assertTrue(featureFlags.inNoteFindEnabled(developerUser.getId()));
        assertFalse(featureFlags.inNoteFindEnabled(otherId));
        assertFalse(featureFlags.inNoteFindEnabled(java.util.UUID.randomUUID()));
        // 다른 플래그와 따로다
        assertFalse(featureFlags.convertHandwritingEnabled(developerUser.getId()));
        assertFalse(featureFlags.loginTutorialEnabled(developerUser.getId()));
        assertFalse(featureFlags.analogyEnabled(developerUser.getId()));
    }

    @Test
    void 노트_안에서_찾기와_필기_변환의_전체_단계에서는_모든_계정에_오고_loginTutorialEnabled_다음에_온다() throws Exception {
        call("PUT", "/api/developer/features/convert_handwriting", "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.audience").value("all"));
        String only = "{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,\"convertHandwritingEnabled\":true}";
        assertEquals(only, body(call("GET", "/api/features", null, developer)));
        assertEquals(only, body(call("GET", "/api/features", null, otherBearer)));
        assertEquals(only, body(call("GET", "/api/features", null, bearer)));
        assertTrue(featureFlags.convertHandwritingEnabled(otherId));
        assertFalse(featureFlags.inNoteFindEnabled(otherId));

        // 계정별 플래그를 모두 켜면 inNoteFindEnabled·convertHandwritingEnabled는 loginTutorialEnabled 다음에 이 차례로 온다
        for (String key : new String[] {"analogy", "reminder", "connections_home", "folder_link", "login_tutorial", "in_note_find"}) {
            call("PUT", "/api/developer/features/" + key, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(status().isOk());
        }
        assertEquals("{\"graphV2Enabled\":false,\"graphV2StarfieldEnabled\":false,\"graphV2SandEnabled\":false,"
                + "\"analogyEnabled\":true,\"reminderEnabled\":true,\"connectionsHomeEnabled\":true,\"folderLinkEnabled\":true,"
                + "\"loginTutorialEnabled\":true,\"inNoteFindEnabled\":true,\"convertHandwritingEnabled\":true}",
                body(call("GET", "/api/features", null, otherBearer)));
    }

    @Test
    void 노트_안에서_찾기와_필기_변환도_개발자_API로_세_단계를_오가고_audience_규칙이_analogy와_같다() throws Exception {
        for (String[] flag : NOTE_FIND_AND_HANDWRITING) {
            String path = "/api/developer/features/" + flag[0];
            call("PUT", path, "{\"enabled\":true,\"audience\":\"all\"}", developer).andExpect(jsonPath("$.audience").value("all"));
            call("PUT", path, "{\"enabled\":true}", developer).andExpect(status().isOk()).andExpect(jsonPath("$.audience").value("all"));
            assertEquals("all", storedAudience(flag[0]));

            // 끄면 developers로 되돌리고, 끌 때 audience가 와도 같다
            call("PUT", path, "{\"enabled\":false,\"audience\":\"all\"}", developer).andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.audience").value("developers"));
            assertEquals("developers", storedAudience(flag[0]));
            assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, developer)));
            assertEquals(FEATURES_BEFORE, body(call("GET", "/api/features", null, otherBearer)));

            JsonNode narrowed = json(call("PUT", path, "{\"enabled\":true,\"audience\":\"developers\"}", developer)
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")));
            assertEquals(java.util.List.of("key", "enabled", "audience", "updatedBy", "updatedAt"), fields(narrowed));
            assertEquals(narrowed, flag(json(call("GET", "/api/developer/features", null, developer)), flag[0]));

            for (String body : new String[] {"{\"enabled\":true,\"audience\":\"everyone\"}", "{\"enabled\":true,\"audience\":\"ALL\"}",
                    "{\"enabled\":true,\"audience\":null}", "{\"enabled\":false,\"audience\":[\"all\"]}"}) {
                call("PUT", path, body, developer).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error.details.fields[0].field").value("audience"))
                        .andExpect(jsonPath("$.error.details.fields[0].reason").value("invalid"));
            }
            call("PUT", path, "{\"enabled\":true,\"audience\":\"all\"}").andExpect(status().isForbidden());
            call("PUT", path, "{\"enabled\":false}", developer).andExpect(status().isOk());
        }
        assertEquals("developers", storedAudience("analogy"));
        assertEquals("developers", storedAudience("login_tutorial"));
    }

    private JsonNode flag(JsonNode list, String key) {
        for (JsonNode flag : list.path("features")) {
            if (key.equals(flag.path("key").asString())) {
                return flag;
            }
        }
        throw new AssertionError("no flag " + key);
    }

    private static java.util.List<String> fields(JsonNode node) {
        var out = new java.util.ArrayList<String>();
        node.propertyNames().forEach(out::add);
        return out;
    }

    private String body(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private String storedAudience() {
        return storedAudience("analogy");
    }

    private String storedAudience(String key) {
        return jdbc.queryForObject("select audience from feature_flag where key=?", String.class, key);
    }
}
