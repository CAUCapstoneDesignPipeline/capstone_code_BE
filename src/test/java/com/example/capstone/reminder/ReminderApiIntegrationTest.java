package com.example.capstone.reminder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.reminder.repository.ReminderDismissalRepository;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 전에 배운 내용 알림의 그만 보기와 열람 기록 API(docs #59, #210). 세 단계 플래그, 멱등, 정규화, 입력 오류,
 * 노트 소유, 노트 삭제 시 기록 삭제, 확인 순서(인증 → 플래그 → 입력 검증 → 노트 소유)를 실제 PostgreSQL에서 본다.
 */
@SpringBootTest(properties = {"capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ReminderApiIntegrationTest extends ApiIntegrationSupport {
    private static final String DISMISSALS = "/api/reminders/dismissals";
    private static final String EVENTS = "/api/reminders/events";
    private static final String FEATURE_DISABLED =
            "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"사용할 수 없는 기능입니다.\"}}";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired
    ReminderDismissalRepository dismissals;

    String developer;
    UUID developerId;

    @BeforeEach
    void reset() {
        jdbc.update("update feature_flag set enabled=false,updated_by=null,updated_at=now(),"
                + "audience=case when key in ('analogy','reminder') then 'developers' else 'all' end");
        jdbc.update("delete from reminder_event");
        jdbc.update("delete from reminder_dismissal");
        AppUser dev = users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now()));
        developerId = dev.getId();
        developer = tokens.issue(developerId);
    }

    private void stage(boolean enabled, String audience) {
        jdbc.update("update feature_flag set enabled=?, audience=? where key='reminder'", enabled, audience);
    }

    private static String dismissal(String keywordKey) {
        return "{\"keywordKey\":" + quote(keywordKey) + "}";
    }

    private static String event(UUID noteId, UUID sourceNoteId, String keywordKey, String type) {
        return "{\"noteId\":\"" + noteId + "\",\"sourceNoteId\":\"" + sourceNoteId + "\",\"keywordKey\":"
                + quote(keywordKey) + ",\"type\":\"" + type + "\"}";
    }

    private static String quote(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", "\\t") + "\"";
    }

    private long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Long.class);
    }

    private List<String> keys(String table) {
        return jdbc.queryForList("select keyword_key from " + table + " order by keyword_key", String.class);
    }

    // 세 단계 플래그

    @Test
    void 꺼짐_단계에서는_모든_계정이_본문과_상관없이_꺼진_기능의_404를_받고_아무것도_기록하지_않는다() throws Exception {
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        String bridges = call("GET", "/api/graph/bridges", null).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        assertEquals(FEATURE_DISABLED, bridges);

        List<String> bodies = java.util.Arrays.asList(dismissal("캐시 메모리"), event(mine, source, "캐시 메모리", "opened"),
                null, "", "   ", "{", "[]", "{}", "{\"keywordKey\":1}", dismissal(" "), dismissal("a".repeat(201)),
                event(mine, UUID.randomUUID(), "캐시 메모리", "opened"), event(mine, source, "캐시 메모리", "closed"));
        for (String token : List.of(bearer, developer)) {
            for (String path : List.of(DISMISSALS, EVENTS)) {
                for (String body : bodies) {
                    String response = call("POST", path, body, token).andExpect(status().isNotFound())
                            .andReturn().getResponse().getContentAsString();
                    assertEquals(FEATURE_DISABLED, response);
                }
            }
        }
        assertEquals(0, count("reminder_dismissal"));
        assertEquals(0, count("reminder_event"));
    }

    @Test
    void 개발자_계정만_단계에서는_개발자_계정만_기록하고_다른_계정은_404다() throws Exception {
        stage(true, "developers");
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        call("POST", DISMISSALS, dismissal("캐시 메모리"), bearer).andExpect(status().isNotFound());
        call("POST", EVENTS, event(mine, source, "캐시 메모리", "opened"), bearer).andExpect(status().isNotFound());
        assertEquals(0, count("reminder_dismissal") + count("reminder_event"));

        call("POST", DISMISSALS, dismissal("캐시 메모리"), developer).andExpect(status().isNoContent());
        UUID devNote = devNote("개발자 노트");
        UUID devSource = devNote("개발자 예전 노트");
        call("POST", EVENTS, event(devNote, devSource, "캐시 메모리", "opened"), developer).andExpect(status().isNoContent());
        assertEquals(1, count("reminder_dismissal"));
        assertEquals(1, count("reminder_event"));
    }

    @Test
    void 전체_단계에서는_모든_계정이_기록한다() throws Exception {
        stage(true, "all");
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        call("POST", DISMISSALS, dismissal("캐시 메모리"), bearer).andExpect(status().isNoContent());
        call("POST", DISMISSALS, dismissal("캐시 메모리"), developer).andExpect(status().isNoContent());
        call("POST", EVENTS, event(mine, source, "캐시 메모리", "navigated"), bearer).andExpect(status().isNoContent());
        assertEquals(2, count("reminder_dismissal"));
        assertEquals(1, count("reminder_event"));
    }

    @Test
    void 플래그를_꺼도_기록은_남고_다시_켜면_그만_보기가_그대로_읽힌다() throws Exception {
        stage(true, "all");
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        call("POST", DISMISSALS, dismissal("캐시 메모리"), bearer).andExpect(status().isNoContent());
        call("POST", EVENTS, event(mine, source, "캐시 메모리", "opened"), bearer).andExpect(status().isNoContent());

        stage(false, "developers");
        call("POST", DISMISSALS, dismissal("스케줄링"), bearer).andExpect(status().isNotFound());
        assertEquals(1, count("reminder_dismissal"));
        assertEquals(1, count("reminder_event"));

        stage(true, "all");
        assertEquals(List.of("캐시 메모리"), dismissals.keywordKeys(userId));
    }

    // 인증과 확인 순서

    @Test
    void 인증이_없으면_플래그와_본문과_상관없이_401이다() throws Exception {
        for (boolean enabled : new boolean[] {false, true}) {
            stage(enabled, "all");
            for (String path : List.of(DISMISSALS, EVENTS)) {
                mvcWithoutToken(path, "{").andExpect(status().isUnauthorized());
            }
        }
    }

    private org.springframework.test.web.servlet.ResultActions mvcWithoutToken(String path, String body) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .contentType("application/json").content(body));
    }

    @Test
    void 확인_순서는_플래그_입력_검증_노트_소유다() throws Exception {
        UUID mine = note("내 노트", null, "본문");
        UUID others = otherNote();
        String wrongBody = event(mine, others, "캐시 메모리", "closed");
        String foreign = event(mine, others, "캐시 메모리", "opened");

        // 꺼짐: 본문이 틀려도, 남의 노트여도 꺼진 기능의 404
        call("POST", EVENTS, wrongBody).andExpect(status().isNotFound()).andExpect(jsonMessage("사용할 수 없는 기능입니다."));
        call("POST", EVENTS, foreign).andExpect(status().isNotFound()).andExpect(jsonMessage("사용할 수 없는 기능입니다."));

        stage(true, "all");
        // 켜짐: 본문이 틀리면 노트 소유를 보기 전에 400
        call("POST", EVENTS, wrongBody).andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.error.code").value("VALIDATION_FAILED"));
        // 본문이 맞고 남의 노트면 노트 404
        call("POST", EVENTS, foreign).andExpect(status().isNotFound()).andExpect(jsonMessage("삭제된 노트입니다"));
        assertEquals(0, count("reminder_event"));
    }

    private static org.springframework.test.web.servlet.ResultMatcher jsonMessage(String message) {
        return org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.error.message").value(message);
    }

    // 그만 보기

    @Test
    void 같은_키워드를_다시_보내도_204이고_한_행이다() throws Exception {
        stage(true, "all");
        call("POST", DISMISSALS, dismissal("캐시 메모리")).andExpect(status().isNoContent())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(""));
        call("POST", DISMISSALS, dismissal("캐시 메모리")).andExpect(status().isNoContent());
        call("POST", DISMISSALS, dismissal("  캐시   메모리 ")).andExpect(status().isNoContent());
        assertEquals(List.of("캐시 메모리"), keys("reminder_dismissal"));
        // 사용자 단위다. 다른 계정의 같은 키워드는 따로 한 행이다.
        stage(true, "all");
        call("POST", DISMISSALS, dismissal("캐시 메모리"), otherBearer).andExpect(status().isNoContent());
        assertEquals(2, count("reminder_dismissal"));
        assertEquals(List.of("캐시 메모리"), dismissals.keywordKeys(userId));
        assertEquals(List.of("캐시 메모리"), dismissals.keywordKeys(otherId));
    }

    @Test
    void 받은_키워드는_정규화해서_저장한다() throws Exception {
        stage(true, "all");
        String decomposed = java.text.Normalizer.normalize("한글 키워드", java.text.Normalizer.Form.NFD);
        List<String> sent = List.of("  Round   ROBIN  ", "Cache\t\nMemory", "\u00A0Hello\u3000World\u00A0", decomposed, "TCP/IP", "I", "ÀÉ");
        for (String keyword : sent) {
            call("POST", DISMISSALS, dismissal(keyword)).andExpect(status().isNoContent());
        }
        // 정렬 순서는 DB 정렬 규칙에 달려 있어 집합으로 견준다.
        assertEquals(java.util.Set.of("cache memory", "hello world", "i", "round robin", "tcp/ip", "àé", "한글 키워드"),
                new java.util.HashSet<>(keys("reminder_dismissal")));
    }

    @Test
    void 코드_포인트_200자까지_받고_정규화한_뒤_길이로_가린다() throws Exception {
        stage(true, "all");
        call("POST", DISMISSALS, dismissal("a".repeat(200))).andExpect(status().isNoContent());
        call("POST", DISMISSALS, dismissal("😀".repeat(200))).andExpect(status().isNoContent());
        // 양끝 공백과 이어진 공백은 길이에 들지 않는다.
        call("POST", DISMISSALS, dismissal("  " + "b".repeat(100) + "    " + "b".repeat(99) + "  ")).andExpect(status().isNoContent());
        assertEquals(3, count("reminder_dismissal"));
        call("POST", DISMISSALS, dismissal("a".repeat(201))).andExpect(status().isBadRequest());
        call("POST", DISMISSALS, dismissal("😀".repeat(201))).andExpect(status().isBadRequest());
        assertEquals(3, count("reminder_dismissal"));
    }

    @Test
    void 그만_보기의_입력_오류는_공통_VALIDATION_형식의_400이고_기록하지_않는다() throws Exception {
        stage(true, "all");
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("본문 없음", null);
        cases.put("빈 본문", "");
        cases.put("JSON 아님", "{");
        cases.put("배열", "[\"캐시\"]");
        cases.put("문자열", "\"캐시\"");
        cases.put("필드 없음", "{}");
        cases.put("null", "{\"keywordKey\":null}");
        cases.put("숫자", "{\"keywordKey\":1}");
        cases.put("배열 값", "{\"keywordKey\":[\"a\"]}");
        cases.put("빈 문자열", dismissal(""));
        cases.put("공백만", dismissal(" \t\n\u00A0 "));
        cases.put("201자", dismissal("a".repeat(201)));
        for (var entry : cases.entrySet()) {
            JsonNode error = json(call("POST", DISMISSALS, entry.getValue()).andExpect(status().isBadRequest())).path("error");
            assertEquals("VALIDATION_FAILED", error.path("code").asString(), entry.getKey());
            String field = error.path("details").path("fields").get(0).path("field").asString();
            assertTrue(field.equals("keywordKey") || field.equals("body"), entry.getKey());
        }
        assertEquals(0, count("reminder_dismissal"));
    }

    @Test
    void 그만_보기_키_목록은_이_사용자의_키만_준다() throws Exception {
        stage(true, "all");
        for (String keyword : List.of("round robin", "cache", "스케줄링")) {
            call("POST", DISMISSALS, dismissal(keyword)).andExpect(status().isNoContent());
        }
        call("POST", DISMISSALS, dismissal("남의 키워드"), otherBearer).andExpect(status().isNoContent());
        assertEquals(java.util.Set.of("cache", "round robin", "스케줄링"), new java.util.HashSet<>(dismissals.keywordKeys(userId)));
        assertEquals(List.of(), dismissals.keywordKeys(UUID.randomUUID()));
    }

    // 열람 기록

    @Test
    void 보낸_만큼_기록하고_받은_값을_정규화해_저장한다() throws Exception {
        stage(true, "all");
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        call("POST", EVENTS, event(mine, source, " Cache   Memory ", "opened")).andExpect(status().isNoContent())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(""));
        call("POST", EVENTS, event(mine, source, "cache memory", "opened")).andExpect(status().isNoContent());
        call("POST", EVENTS, event(mine, source, "cache memory", "navigated")).andExpect(status().isNoContent());

        var rows = jdbc.queryForList("select user_id, note_id, source_note_id, keyword_key, type, created_at from reminder_event order by type, id");
        assertEquals(3, rows.size());
        assertEquals(List.of("navigated", "opened", "opened"), rows.stream().map(row -> row.get("type")).toList());
        for (var row : rows) {
            assertEquals(userId, row.get("user_id"));
            assertEquals(mine, row.get("note_id"));
            assertEquals(source, row.get("source_note_id"));
            assertEquals("cache memory", row.get("keyword_key"));
            assertTrue(row.get("created_at") != null);
        }
        assertEquals(3, jdbc.queryForObject("select count(distinct id) from reminder_event", Long.class));
        // 열람 기록은 그만 보기에 영향을 주지 않는다.
        assertEquals(0, count("reminder_dismissal"));
    }

    @Test
    void 열람_기록의_입력_오류는_400이고_먼저_걸린_필드를_알린다() throws Exception {
        stage(true, "all");
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        String base = event(mine, source, "캐시", "opened");
        for (var entry : List.of(
                Map.entry("body", ""), Map.entry("body", "{"),
                Map.entry("noteId", "{\"sourceNoteId\":\"" + source + "\",\"keywordKey\":\"캐시\",\"type\":\"opened\"}"),
                Map.entry("noteId", base.replace(mine.toString(), "not-a-uuid")),
                Map.entry("noteId", base.replace(mine.toString(), mine.toString().replace("-", ""))),
                Map.entry("sourceNoteId", base.replace("\"sourceNoteId\":\"" + source + "\"", "\"sourceNoteId\":null")),
                Map.entry("sourceNoteId", base.replace(source.toString(), "1-1-1-1-1")),
                Map.entry("keywordKey", event(mine, source, "", "opened")),
                Map.entry("keywordKey", event(mine, source, "   ", "opened")),
                Map.entry("keywordKey", event(mine, source, "a".repeat(201), "opened")),
                Map.entry("type", event(mine, source, "캐시", "closed")),
                Map.entry("type", event(mine, source, "캐시", "Opened")),
                Map.entry("type", event(mine, source, "캐시", "")),
                Map.entry("type", base.replace("\"type\":\"opened\"", "\"type\":1")),
                Map.entry("type", base.replace(",\"type\":\"opened\"", "")))) {
            JsonNode error = json(call("POST", EVENTS, entry.getValue()).andExpect(status().isBadRequest())).path("error");
            assertEquals("VALIDATION_FAILED", error.path("code").asString(), entry.getValue());
            assertEquals(entry.getKey(), error.path("details").path("fields").get(0).path("field").asString(), entry.getValue());
        }
        call("POST", EVENTS, null).andExpect(status().isBadRequest());
        assertEquals(0, count("reminder_event"));
    }

    @Test
    void 두_노트_가운데_내_것이_아닌_것이_있으면_어느_쪽인지_알리지_않는_같은_404이고_행이_생기지_않는다() throws Exception {
        stage(true, "all");
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        UUID others = otherNote();
        UUID missing = UUID.randomUUID();
        List<String> bodies = List.of(
                event(others, source, "캐시", "opened"),
                event(mine, others, "캐시", "opened"),
                event(others, others, "캐시", "navigated"),
                event(missing, source, "캐시", "opened"),
                event(mine, missing, "캐시", "opened"),
                event(missing, missing, "캐시", "opened"));
        String first = null;
        for (String body : bodies) {
            String response = call("POST", EVENTS, body).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
            first = first == null ? response : first;
            assertEquals(first, response, body);
        }
        assertEquals("NOT_FOUND", mapper.readTree(first).path("error").path("code").asString());
        assertEquals(0, count("reminder_event"));
        // 같은 요청이라도 남의 노트가 아니면 기록된다.
        call("POST", EVENTS, event(mine, source, "캐시", "opened")).andExpect(status().isNoContent());
        call("POST", EVENTS, event(mine, mine, "캐시", "opened")).andExpect(status().isNoContent());
        assertEquals(2, count("reminder_event"));
    }

    @Test
    void 노트를_지우면_그_노트가_표시_노트나_예전_노트인_기록이_지워지고_그만_보기는_남는다() throws Exception {
        stage(true, "all");
        UUID shown = note("표시 노트", null, "본문");
        UUID old = note("예전 노트", null, "본문");
        UUID third = note("셋째 노트", null, "본문");
        call("POST", DISMISSALS, dismissal("캐시")).andExpect(status().isNoContent());
        call("POST", EVENTS, event(shown, old, "캐시", "opened")).andExpect(status().isNoContent());
        call("POST", EVENTS, event(shown, old, "캐시", "navigated")).andExpect(status().isNoContent());
        call("POST", EVENTS, event(third, old, "캐시", "opened")).andExpect(status().isNoContent());
        call("POST", EVENTS, event(third, shown, "캐시", "opened")).andExpect(status().isNoContent());
        call("POST", EVENTS, event(third, third, "캐시", "opened")).andExpect(status().isNoContent());
        assertEquals(5, count("reminder_event"));

        // 표시가 있던 노트를 지우면 그 노트가 note_id인 것과 source_note_id인 것이 모두 지워진다.
        call("DELETE", "/api/notes/" + shown, null).andExpect(status().isNoContent());
        assertEquals(2, count("reminder_event"));
        call("DELETE", "/api/notes/" + old, null).andExpect(status().isNoContent());
        assertEquals(1, count("reminder_event"));
        call("DELETE", "/api/notes/" + third, null).andExpect(status().isNoContent());
        assertEquals(0, count("reminder_event"));
        assertEquals(List.of("캐시"), keys("reminder_dismissal"));
    }

    @Test
    void 지운_노트로는_더_기록되지_않는다() throws Exception {
        stage(true, "all");
        UUID mine = note("내 노트", null, "본문");
        UUID source = note("예전 노트", null, "본문");
        call("DELETE", "/api/notes/" + source, null).andExpect(status().isNoContent());
        call("POST", EVENTS, event(mine, source, "캐시", "opened")).andExpect(status().isNotFound());
        assertEquals(0, count("reminder_event"));
    }

    // 다른 사용자와 주제

    private UUID otherNote() throws Exception {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("title", "남의 노트");
        fields.put("topicId", null);
        fields.put("body", "남의 본문");
        return UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(fields), otherBearer)
                .andExpect(status().isCreated())).path("id").asString());
    }

    private UUID devNote(String title) throws Exception {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("title", title);
        fields.put("topicId", null);
        fields.put("body", "본문");
        return UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(fields), developer)
                .andExpect(status().isCreated())).path("id").asString());
    }
}
