package com.example.capstone.reminder;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.note.service.NoteService;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;
import com.example.capstone.reminder.repository.ReminderDismissalRepository;
import com.example.capstone.reminder.repository.ReminderEventRepository;
import com.example.capstone.reminder.repository.ReminderSenseDecisionRepository;
import com.example.capstone.reminder.repository.ReminderSourceRepository;
import com.example.capstone.reminder.service.ReminderService;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 전에 배운 내용 알림의 조회 API(GET /notes/{noteId}/reminders, #210). 분석 결과(작업·snapshot·개념 항목)는 분석 작업이 쓰는 표에 직접 넣고,
 * 노트·주제·그만 보기는 API로 만든다. 세 단계 플래그, 확인 순서, 다른 사용자의 노트를 세지 않음, 그만 보기, 지운 노트, 본문이 바뀐 예전 노트,
 * 분석 전 노트, 꺼진 계정의 기존 API 응답이 이 기능의 행과 무관함, 시점을 최상위 주제의 수강 학기로 가림을 실제 PostgreSQL에서 본다.
 * 노트는 모두 지어낸 것이다.
 */
@SpringBootTest(properties = {"capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ReminderReadIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    static final String HASH_DEF = "해시 테이블은 키를 값에 대응시키는 자료 구조이다.";
    /** 예전 노트와 지금 노트. 다른 뜻 문턱을 넘도록 둘 다 충돌 처리를 말한다(충돌 처리는 정의 꼴 문장이 없어 표시되지 않는다). */
    static final String OLD = "# 정리\n\n" + HASH_DEF + " 충돌 처리가 필요하다.\n";
    static final String NOW = "# 인덱스\n\n인덱스는 해시 테이블로 만든다. 충돌 처리도 본다.\n";
    static final String[] BOTH = {"해시 테이블", "충돌 처리"};
    static final long T0 = 1_800_000_000L;

    @Autowired FeatureFlagService features;
    @Autowired NoteService noteService;
    @Autowired ReminderDismissalRepository dismissals;
    @Autowired ReminderEventRepository events;
    @Autowired ReminderSourceRepository sources;
    @Autowired ReminderSenseDecisionRepository senseDecisions;

    @BeforeEach
    void reset() {
        stage(true, "all");
    }

    private void stage(boolean enabled, String audience) {
        jdbc.update("update feature_flag set enabled=?, audience=? where key='reminder'", enabled, audience);
    }

    // ---- 응답 모양 ----

    @Test
    void 켜진_계정은_계약의_모양으로_표시를_받는다() throws Exception {
        UUID ds = topic("자료구조", 2024, "first");
        UUID hashing = childTopic("해시", ds);
        UUID db = topic("데이터베이스", 2024, "second");
        UUID old = note("해시 테이블 정리", hashing, OLD);
        UUID now = note("인덱스", db, NOW);
        analyze(userId, old, BOTH);
        analyze(userId, now, BOTH);
        // 분석 뒤에 지금 노트를 고쳐도 위치는 분석이 본 version 기준이다
        call("PUT", "/api/notes/" + now, mapper.writeValueAsString(Map.of("title", "인덱스", "body", NOW + "더 썼다.\n", "version", 0)))
                .andExpect(status().isOk());

        ResultActions result = call("GET", "/api/notes/" + now + "/reminders", null).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        JsonNode body = json(result);
        assertEquals(List.of("noteId", "noteVersion", "items"), fields(body));
        assertEquals(now.toString(), body.path("noteId").asString());
        assertEquals(0, body.path("noteVersion").asInt());
        assertEquals(1, body.path("items").size());
        JsonNode item = body.path("items").get(0);
        assertEquals(List.of("keyword", "keywordKey", "startOffset", "endOffset", "surface", "timing", "source"), fields(item));
        assertEquals("해시 테이블", item.path("keyword").asString());
        assertEquals("해시 테이블", item.path("keywordKey").asString());
        assertEquals(NOW.indexOf("해시 테이블"), item.path("startOffset").asInt());
        assertEquals(NOW.indexOf("해시 테이블") + 6, item.path("endOffset").asInt());
        assertEquals("해시 테이블", item.path("surface").asString());
        assertEquals("earlier", item.path("timing").asString());
        JsonNode source = item.path("source");
        assertEquals(List.of("noteId", "noteTitle", "topicId", "topicName", "noteVersion", "startOffset", "endOffset", "quote"), fields(source));
        assertEquals(old.toString(), source.path("noteId").asString());
        assertEquals("해시 테이블 정리", source.path("noteTitle").asString());
        assertEquals(ds.toString(), source.path("topicId").asString());   // 하위 주제가 아니라 최상위 주제
        assertEquals("자료구조", source.path("topicName").asString());
        assertEquals(0, source.path("noteVersion").asInt());
        assertEquals(OLD.indexOf(HASH_DEF), source.path("startOffset").asInt());
        assertEquals(OLD.indexOf(HASH_DEF) + HASH_DEF.length(), source.path("endOffset").asInt());
        assertEquals(HASH_DEF, source.path("quote").asString());
    }

    @Test
    void 미분류_예전_노트와_대문자_이름() throws Exception {
        UUID net = topic("네트워크", 2025, "first");
        String old = "Round Robin: 프로세스마다 같은 시간 조각을 돌아가며 준다. 문맥 교환이 일어난다.\n";
        String now = "링크 스케줄러도 round robin 방식이 있다. 문맥 교환은 없다.\n";
        UUID o = note("스케줄링", null, old);
        UUID n = note("링크 계층", net, now);
        analyze(userId, o, "Round Robin", "문맥 교환");
        analyze(userId, n, "round robin", "문맥 교환");
        JsonNode item = reminders(n).path("items").get(0);
        assertEquals("round robin", item.path("keyword").asString());
        assertEquals("round robin", item.path("keywordKey").asString());
        assertEquals("unknown", item.path("timing").asString());   // 미분류 노트는 학기가 없다
        assertTrue(item.path("source").path("topicId").isNull());
        assertTrue(item.path("source").path("topicName").isNull());
        assertEquals("Round Robin: 프로세스마다 같은 시간 조각을 돌아가며 준다.", item.path("source").path("quote").asString());
    }

    // ---- 시점: 최상위 주제의 수강 학기 ----

    @Test
    void 학기를_고치면_다음_조회에_바로_반영된다() throws Exception {
        UUID ds = topic("자료구조", 2024, "first");
        UUID db = topic("데이터베이스", 2024, "second");
        UUID now = pair(ds, db);
        assertEquals("earlier", timing(now));
        term(ds, 2024, "second");
        assertEquals("unknown", timing(now));      // 같은 학기
        term(ds, 2025, "first");
        assertNull(timing(now));                   // 예전 과목이 뒤라 뺀다
        term(db, 2025, "winter");
        assertEquals("earlier", timing(now));      // 지금 과목의 학기를 고쳐도 같다
        call("PATCH", "/api/topics/" + ds, "{\"termYear\":null,\"term\":null}").andExpect(status().isOk());
        assertEquals("unknown", timing(now));      // 비우면 unknown
        // 학기를 겨울 → 이듬해 1학기 순으로 본다
        term(ds, 2025, "winter");
        term(db, 2026, "first");
        assertEquals("earlier", timing(now));
        // 그만 보기는 학기와 무관하게 그대로다
        call("POST", "/api/reminders/dismissals", "{\"keywordKey\":\"해시 테이블\"}").andExpect(status().isNoContent());
        term(ds, 2020, "first");
        assertTrue(reminders(now).path("items").isEmpty());
    }

    @Test
    void 주제를_다른_주제_아래로_옮겨_학기가_비면_unknown이다() throws Exception {
        UUID ds = topic("자료구조", 2024, "first");
        UUID db = topic("데이터베이스", 2024, "second");
        UUID plain = topic("모음");
        UUID now = pair(ds, db);
        assertEquals("earlier", timing(now));
        // 학기가 없는 주제 아래로 옮기면 예전 노트의 최상위 주제는 그 주제다
        call("PUT", "/api/topics/" + ds + "/parent", "{\"parentId\":\"" + plain + "\"}").andExpect(status().isOk());
        assertEquals("unknown", timing(now));
        assertEquals(plain.toString(), reminders(now).path("items").get(0).path("source").path("topicId").asString());
        // 다시 최상위로 올려도 학기는 비어 있다
        call("PUT", "/api/topics/" + ds + "/parent", "{\"parentId\":null}").andExpect(status().isOk());
        assertEquals("unknown", timing(now));
        // 학기가 있는 주제 아래로 옮기면 그 주제의 학기를 따른다
        UUID later = topic("나중 과목", 2025, "first");
        call("PUT", "/api/topics/" + ds + "/parent", "{\"parentId\":\"" + later + "\"}").andExpect(status().isOk());
        assertNull(timing(now));
    }

    @Test
    void 하위_주제의_노트는_최상위_주제의_학기를_따른다() throws Exception {
        UUID ds = topic("자료구조", 2024, "first");
        UUID db = topic("데이터베이스", 2024, "second");
        // 두 노트 모두 두 단계 아래 하위 주제에 둔다
        UUID oldTopic = childTopic("충돌", childTopic("해시", ds));
        UUID nowTopic = childTopic("색인", childTopic("물리 설계", db));
        UUID now = pair(oldTopic, nowTopic);
        assertEquals("earlier", timing(now));
        term(ds, 2025, "first");
        assertNull(timing(now));
        term(db, 2025, "first");
        assertEquals("unknown", timing(now));
        // 하위 주제에는 학기를 적을 수 없다
        call("PATCH", "/api/topics/" + nowTopic, "{\"termYear\":2020,\"term\":\"first\"}").andExpect(status().isBadRequest());
    }

    @Test
    void 학기를_하나도_적지_않은_사용자는_모든_표시가_unknown이고_빠지는_표시가_없다() throws Exception {
        // 키워드마다 그 키워드를 정의한 예전 노트가 하나씩 있다. 지금 노트보다 훨씬 나중에 쓴 노트, 먼저 쓴 노트, 같은 때 쓴 노트, 미분류 노트다
        String[] keywords = {"해시 테이블", "가상 메모리", "라우팅 표", "세마포어 변수"};
        String[] topics = {"자료구조", "운영체제", "네트워크", null};
        long[] created = {T0 + 86_400L * 100, T0 - 86_400L * 100, T0, T0 + 86_400L * 365};
        Map<String, UUID> olds = new LinkedHashMap<>();
        for (int i = 0; i < keywords.length; i++) {
            UUID o = note("정리 " + i, topics[i] == null ? null : topic(topics[i]), "# 정리\n\n" + keywords[i] + "는 시험용으로 지어낸 개념이다. 충돌 처리가 필요하다.\n");
            createdAt(o, created[i]);
            analyze(userId, o, keywords[i], "충돌 처리");
            olds.put(keywords[i], o);
        }
        UUID now = note("인덱스", topic("데이터베이스"), "# 인덱스\n\n" + String.join("와 ", keywords) + "를 쓴다. 충돌 처리도 본다.\n");
        createdAt(now, T0);
        analyze(userId, now, "해시 테이블", "가상 메모리", "라우팅 표", "세마포어 변수", "충돌 처리");
        JsonNode items = reminders(now).path("items");
        Map<String, String> shown = new LinkedHashMap<>();
        for (JsonNode item : items) {
            assertEquals("unknown", item.path("timing").asString(), item.toString());
            shown.put(item.path("keywordKey").asString(), item.path("source").path("noteId").asString());
        }
        Map<String, String> expected = new LinkedHashMap<>();
        olds.forEach((key, id) -> expected.put(key, id.toString()));
        assertEquals(expected, shown);
    }

    @Test
    void 다른_사용자의_주제_학기는_내_결과에_영향이_없다() throws Exception {
        UUID ds = topic("자료구조", 2024, "first");
        UUID db = topic("데이터베이스", 2024, "second");
        UUID now = pair(ds, db);
        String before = text(now);
        assertEquals("earlier", timing(now));
        // 다른 사용자가 같은 이름의 주제에 거꾸로 된 학기를 적고 같은 노트를 쓴다
        for (String[] t : new String[][] {{"자료구조", "2030"}, {"데이터베이스", "2001"}}) {
            UUID topic = UUID.fromString(json(call("POST", "/api/topics", mapper.writeValueAsString(Map.of("name", t[0], "termYear", Integer.parseInt(t[1]),
                    "term", "winter")), otherBearer).andExpect(status().isCreated())).path("id").asString());
            UUID o = otherNote("남의 " + t[0], topic, t[0].equals("자료구조") ? OLD : NOW);
            analyze(otherId, o, BOTH);
        }
        assertEquals(before, text(now));
        // 남의 주제에 내 학기를 적을 수 없다
        call("PATCH", "/api/topics/" + ds, "{\"termYear\":2030,\"term\":\"first\"}", otherBearer).andExpect(status().isNotFound());
        assertEquals(before, text(now));
    }

    @Test
    void 시점의_출처가_작성_시각인_설정에서는_이전_동작이_나온다() throws Exception {
        // 이전 운영 설정: 노트 작성 시각(초)을 견주고 창은 600초다. 학기는 보지 않는다
        JsonMapper plain = JsonMapper.builder().build();
        ObjectNode config;
        try (var in = getClass().getResourceAsStream("/reminder/criteria.json")) {
            config = (ObjectNode) plain.readTree(in);
        }
        ((ObjectNode) config.path("timing")).put("source", "created").put("window", 600);
        ReminderService created = new ReminderService(features, users, noteService, dismissals, events, sources,
                new ReminderCriteria(ReminderCriteriaConfig.parse(config, plain)), senseDecisions);
        UUID ds = topic("자료구조", 2030, "first");     // 학기로는 예전 과목이 뒤다
        UUID db = topic("데이터베이스", 2020, "first");
        UUID[] pair = notes(ds, db);
        UUID old = pair[0];
        UUID now = pair[1];
        assertNull(timing(now));                       // 운영 설정(학기)으로는 뺀다
        createdAt(old, T0);
        createdAt(now, T0 + 601);
        assertEquals("earlier", timing(created, now));
        createdAt(now, T0 + 600);
        assertEquals("unknown", timing(created, now));
        createdAt(now, T0 - 600);
        assertEquals("unknown", timing(created, now));
        createdAt(now, T0 - 601);
        assertNull(timing(created, now));
        // 학기를 비워도 작성 시각으로 가린다
        call("PATCH", "/api/topics/" + ds, "{\"termYear\":null,\"term\":null}").andExpect(status().isOk());
        assertNull(timing(created, now));
        assertEquals("unknown", timing(now));
    }

    private String timing(ReminderService service, UUID now) {
        var items = service.list(userId, now).items();
        return items.isEmpty() ? null : items.getFirst().timing();
    }

    // ---- 플래그와 확인 순서 ----

    @Test
    void 세_단계_플래그에_따라_꺼진_계정은_빈_목록을_받는다() throws Exception {
        UUID n = seedPair();
        String empty = "{\"noteId\":\"" + n + "\",\"noteVersion\":null,\"items\":[]}";

        stage(false, "developers");
        assertEquals(empty, text(n));
        stage(true, "developers");
        assertEquals(empty, text(n));
        jdbc.update("update app_user set email='dev@example.com' where id=?", userId);
        try {
            assertEquals(1, reminders(n).path("items").size());
        } finally {
            jdbc.update("update app_user set email='fixture@example.com' where id=?", userId);
        }
        assertEquals(empty, text(n));
        stage(true, "all");
        assertEquals(1, reminders(n).path("items").size());
        stage(false, "developers");
        call("GET", "/api/notes/" + n + "/reminders", null).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void 남의_노트와_없는_노트는_플래그와_상관없이_노트_조회와_같은_404다() throws Exception {
        UUID mine = seedPair();
        UUID others = otherNote("남의 노트", null, NOW);
        for (boolean enabled : new boolean[] {false, true}) {
            stage(enabled, "all");
            for (UUID id : List.of(others, UUID.randomUUID())) {
                String expected = call("GET", "/api/notes/" + id, null).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                String actual = call("GET", "/api/notes/" + id + "/reminders", null).andExpect(status().isNotFound()).andReturn().getResponse()
                        .getContentAsString(StandardCharsets.UTF_8);
                assertEquals(expected, actual);
            }
            // 다른 사용자도 내 노트를 볼 수 없다
            call("GET", "/api/notes/" + mine + "/reminders", null, otherBearer).andExpect(status().isNotFound());
            mvc.perform(MockMvcRequestBuilders.get("/api/notes/" + mine + "/reminders")).andExpect(status().isUnauthorized());
        }
    }

    // ---- 사용자 범위 ----

    @Test
    void 다른_사용자의_노트와_키워드와_주제는_결과도_세는_수도_바꾸지_않는다() throws Exception {
        // 내 노트: 해시 테이블을 가진 노트 5개(df 5)가 주제 4개에 있어 흔한 키워드 문턱 바로 아래다
        UUID db = topic("데이터베이스");
        UUID now = note("인덱스", db, NOW);
        createdAt(now, T0 + 3600);
        analyze(userId, now, BOTH);
        String[] names = {"자료구조", "운영체제", "네트워크"};
        for (int i = 0; i < 4; i++) {
            UUID t = i < 3 ? topic(names[i]) : jdbc.queryForObject("select id from topic where user_id=? and name='자료구조'", UUID.class, userId);
            UUID o = note("정리 " + i, t, OLD);
            createdAt(o, T0 + i);
            analyze(userId, o, BOTH);
        }
        // 정의 문장이 없는 내 키워드: 캐시 메모리
        UUID cache = note("캐시 언급", topic("컴퓨터구조"), "캐시 메모리를 쓴다. 충돌 처리도 본다.\n");
        createdAt(cache, T0);
        analyze(userId, cache, "캐시 메모리", "충돌 처리");
        call("PUT", "/api/notes/" + now, mapper.writeValueAsString(Map.of("title", "인덱스", "body", NOW + "캐시 메모리도 본다.\n", "version", 0))).andExpect(status().isOk());
        analyze(userId, now, "해시 테이블", "충돌 처리", "캐시 메모리");
        String before = text(now);
        assertEquals(1, json(call("GET", "/api/notes/" + now + "/reminders", null)).path("items").size(), before);

        // 다른 사용자: 같은 키워드를 다른 주제 여섯 곳의 노트 여섯 개에 두고, 캐시 메모리의 정의 문장도 둔다
        for (int i = 0; i < 6; i++) {
            UUID t = UUID.fromString(json(call("POST", "/api/topics", mapper.writeValueAsString(Map.of("name", "남의 주제 " + i)), otherBearer)
                    .andExpect(status().isCreated())).path("id").asString());
            UUID o = otherNote("남의 정리 " + i, t, OLD + "캐시 메모리는 자주 쓰는 데이터를 둔 빠른 저장소이다.\n");
            createdAt(o, T0 - 10_000);
            analyze(otherId, o, "해시 테이블", "충돌 처리", "캐시 메모리");
        }
        assertEquals(before, text(now));
        // 남의 그만 보기도 내게 영향이 없다
        call("POST", "/api/reminders/dismissals", "{\"keywordKey\":\"해시 테이블\"}", otherBearer).andExpect(status().isNoContent());
        assertEquals(before, text(now));
    }

    @Test
    void 그만_보기한_키워드는_나오지_않는다() throws Exception {
        UUID n = seedPair();
        assertEquals(1, reminders(n).path("items").size());
        call("POST", "/api/reminders/dismissals", "{\"keywordKey\":\"  해시   테이블 \"}").andExpect(status().isNoContent());
        assertTrue(reminders(n).path("items").isEmpty());
        assertEquals(0, reminders(n).path("noteVersion").asInt());
    }

    // ---- 지운 노트와 바뀐 본문 ----

    @Test
    void 지운_노트는_예전_노트로_쓰지_않고_다음_노트로_넘어간다() throws Exception {
        UUID ds = topic("자료구조");
        UUID os = topic("운영체제");
        UUID db = topic("데이터베이스");
        UUID titled = note("해시 테이블", ds, OLD);
        UUID other = note("정리", os, OLD);
        UUID now = note("인덱스", db, NOW);
        // 지금 노트의 분석 작업이 두 예전 노트도 함께 본다(분석 작업은 여러 노트를 함께 본다). 예전 노트를 지워도 snapshot 행은 남는다
        UUID job = job(userId, now, Instant.now());
        snapshot(userId, job, now, BOTH);
        snapshot(userId, job, titled, BOTH);
        snapshot(userId, job, other, BOTH);
        assertEquals(titled.toString(), reminders(now).path("items").get(0).path("source").path("noteId").asString());

        call("DELETE", "/api/notes/" + titled, null).andExpect(status().isNoContent());
        assertEquals(1, jdbc.queryForObject("select count(*) from analysis_snapshot where original_note_id=? and note_id is null", Integer.class, titled));
        assertEquals(other.toString(), reminders(now).path("items").get(0).path("source").path("noteId").asString());

        call("DELETE", "/api/notes/" + other, null).andExpect(status().isNoContent());
        assertTrue(reminders(now).path("items").isEmpty());

        // 지금 노트는 분석 결과가 있어 API로는 지울 수 없으므로 행을 직접 지운다
        jdbc.update("delete from note where id=?", now);
        call("GET", "/api/notes/" + now + "/reminders", null).andExpect(status().isNotFound());
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void 정규식이_시간_상한을_넘으면_200에_빈_표시이고_로그에는_노트_id만_남긴다(org.springframework.boot.test.system.CapturedOutput output)
            throws Exception {
        // "캐시 메모리:" 뒤 공백은 정의 꼴 정규식을 공백 수의 제곱으로 느리게 해 시간 상한을 넘긴다(ReminderCriteriaTest). snapshot 본문은 5만 자까지다
        String old = "캐시 메모리:" + " ".repeat(49_000) + "x\n충돌 처리가 필요하다.\n";
        UUID o = note("정리", topic("자료구조"), old);
        UUID now = note("인덱스", topic("데이터베이스"), "인덱스는 캐시 메모리로 만든다. 충돌 처리도 본다.\n");
        analyze(userId, o, "캐시 메모리", "충돌 처리");
        analyze(userId, now, "캐시 메모리", "충돌 처리");

        assertEquals("{\"noteId\":\"" + now + "\",\"noteVersion\":0,\"items\":[]}", text(now));
        List<String> warned = output.getAll().lines().filter(line -> line.contains("시간 상한을 넘어")).toList();
        assertEquals(1, warned.size(), warned.toString());
        assertTrue(warned.getFirst().contains("WARN"), warned.getFirst());
        assertTrue(warned.getFirst().contains("note=" + now), warned.getFirst());
        assertFalse(warned.getFirst().contains("캐시 메모리") || warned.getFirst().contains("충돌 처리") || warned.getFirst().contains(o.toString()),
                warned.getFirst());
    }

    @Test
    void 예전_노트의_문장이_지금_본문에서_사라지면_다음_노트로_넘어간다() throws Exception {
        UUID ds = topic("자료구조");
        UUID os = topic("운영체제");
        UUID db = topic("데이터베이스");
        UUID titled = note("해시 테이블", ds, OLD);
        UUID other = note("정리", os, OLD);
        UUID now = note("인덱스", db, NOW);
        analyze(userId, titled, BOTH);
        analyze(userId, other, BOTH);
        analyze(userId, now, BOTH);
        assertEquals(titled.toString(), source(now));

        edit(titled, "해시 테이블", "# 정리\n\n해시 테이블 설명을 지웠다. 충돌 처리가 필요하다.\n", 0);
        assertEquals(other.toString(), source(now));
        // 문장이 다른 자리로 옮겨 가도 글자 그대로 남아 있으면 쓴다(위치는 분석이 본 본문 기준)
        edit(titled, "해시 테이블", "앞에 한 줄을 더 썼다.\n" + OLD, 1);
        assertEquals(titled.toString(), source(now));
        assertEquals(OLD.indexOf(HASH_DEF), reminders(now).path("items").get(0).path("source").path("startOffset").asInt());

        edit(titled, "해시 테이블", "다 지웠다.", 2);
        edit(other, "정리", "다 지웠다.", 0);
        assertTrue(reminders(now).path("items").isEmpty());
    }

    // ---- 분석 결과 고르기 ----

    @Test
    void 분석된_적_없는_노트는_빈_목록이고_노트마다_성공한_가장_최근_분석을_쓴다() throws Exception {
        UUID ds = topic("자료구조");
        UUID db = topic("데이터베이스");
        UUID old = note("정리", ds, OLD);
        UUID now = note("인덱스", db, NOW);
        analyze(userId, old, BOTH);
        String empty = "{\"noteId\":\"" + now + "\",\"noteVersion\":null,\"items\":[]}";
        assertEquals(empty, text(now));

        // 언급 위치가 없는 키워드와 추천 지식에서 올라온 키워드는 쓰지 않는다
        UUID first = job(userId, now, Instant.parse("2027-01-01T00:00:00Z"));
        UUID snap = snapshot(userId, first, now, new String[0]);
        item(userId, first, snap, concept("해시 테이블", NOW, "generated"));
        item(userId, first, snap, concept("충돌 처리", "", null));
        JsonNode generated = reminders(now);
        assertEquals(0, generated.path("noteVersion").asInt());
        assertTrue(generated.path("items").isEmpty());

        // 더 새로 성공한 분석이 있으면 그것을 쓴다. 실패한 작업과 개념이 없는 분석은 건너뛴다
        edit(now, "인덱스", "앞줄.\n" + NOW, 0);
        UUID second = job(userId, now, Instant.parse("2027-01-02T00:00:00Z"));
        snapshot(userId, second, now, BOTH);
        UUID failed = job(userId, now, Instant.parse("2027-01-03T00:00:00Z"));
        jdbc.update("update analysis_job set status='failed', lifecycle_state='failed' where id=?", failed);
        snapshot(userId, failed, now, new String[0]);
        item(userId, failed, jdbc.queryForObject("select id from analysis_snapshot where job_id=?", UUID.class, failed), concept("다른 개념", "다른 개념", null));
        UUID bare = job(userId, now, Instant.parse("2027-01-04T00:00:00Z"));
        snapshot(userId, bare, now, new String[0]);
        JsonNode latest = reminders(now);
        assertEquals(1, latest.path("noteVersion").asInt());
        assertEquals(("앞줄.\n" + NOW).indexOf("해시 테이블"), latest.path("items").get(0).path("startOffset").asInt());
    }

    @Test
    void 키가_같은_개념_항목은_하나로_합치고_200자를_넘거나_빈_키워드는_버린다() throws Exception {
        String tcpDef = "TCP는 연결을 맺고 순서를 보장하는 전송 프로토콜이다.";
        String udpDef = "UDP는 연결 없이 데이터그램을 보내는 전송 프로토콜이다.";
        String longest = "b".repeat(200);
        String tooLong = "c".repeat(201);
        // 예전 노트: TCP 1번과 tcp 29번(합치면 30개라 앞의 20개만 남는다), UDP 21번(항목이 하나라 자르지 않는다)
        String old = tcpDef + "\n" + udpDef + "\n" + longest + "는 이름이 아주 긴 시험용 개념이다.\n" + tooLong + "는 이름이 더 긴 시험용 개념이다.\n"
                + "tcp 재전송. ".repeat(29) + "\n" + "UDP 포트. ".repeat(20) + "\n";
        // 지금 노트: 맨 앞 언급은 소문자 tcp인데, 이름은 항목 id가 앞선 TCP 항목의 것이다
        String now = "tcp 소켓을 연다. TCP와 UDP를 견준다. " + longest + " " + tooLong + "\n";
        UUID o = note("전송 계층 정리", topic("네트워크"), old);
        UUID n = note("소켓 실습", topic("시스템 프로그래밍"), now);
        createdAt(o, T0);
        createdAt(n, T0 + 3600);
        for (UUID id : List.of(o, n)) {
            String body = id.equals(o) ? old : now;
            UUID job = job(userId, id, Instant.now());
            UUID snap = snapshot(userId, job, id, new String[0]);
            item(userId, job, snap, new UUID(0, id.equals(o) ? 1 : 11), concept("TCP", body, null));
            item(userId, job, snap, new UUID(0, id.equals(o) ? 2 : 12), concept("tcp", body, null));
            item(userId, job, snap, new UUID(0, id.equals(o) ? 3 : 13), concept("UDP", body, null));
            item(userId, job, snap, new UUID(0, id.equals(o) ? 4 : 14), concept(longest, body, null));
            item(userId, job, snap, new UUID(0, id.equals(o) ? 5 : 15), concept(tooLong, body, null));
            ObjectNode blank = concept("   ", "", null);
            ((ArrayNode) blank.path("mentions")).addObject().put("surface", " ").put("startOffset", 3).put("endOffset", 4);
            item(userId, job, snap, new UUID(0, id.equals(o) ? 6 : 16), blank);
        }

        JsonNode items = reminders(n).path("items");
        // 순서는 먼저 지금 노트의 언급 수(tcp는 TCP 1 + tcp 1을 합쳐 2, 나머지 1)이고, 같으면 예전 노트의 언급 수(UDP 21 > b×200 1)다.
        // 예전 노트의 tcp 언급은 합친 30개를 20개로 자른다
        List<String> keys = new ArrayList<>();
        items.forEach(item -> keys.add(item.path("keywordKey").asString()));
        assertEquals(List.of("tcp", "udp", longest), keys);
        JsonNode tcp = items.get(0);
        assertEquals("TCP", tcp.path("keyword").asString());
        assertEquals(0, tcp.path("startOffset").asInt());
        assertEquals(3, tcp.path("endOffset").asInt());
        assertEquals("tcp", tcp.path("surface").asString());
        assertEquals(tcpDef, tcp.path("source").path("quote").asString());
        assertEquals(longest, items.get(2).path("keyword").asString());
    }

    @Test
    void 분석_결과를_고르는_조회는_개념_항목을_작업과_snapshot의_색인으로_읽는다() throws Exception {
        // 두 사용자의 노트 30개씩, 노트마다 개념·관계·근거 항목 90개. 표가 작아 계획기가 표 전체 읽기를 고르므로 그것만 끄고 본다
        for (int i = 0; i < 30; i++) {
            analyze(userId, note("노트 " + i, null, "본문 " + i));
            analyze(otherId, otherNote("남의 노트 " + i, null, "본문 " + i));
        }
        jdbc.update("""
                insert into analysis_graph_item(id,user_id,job_id,snapshot_id,kind,external_ref,value)
                select gen_random_uuid(),s.user_id,s.job_id,s.id,k.kind,k.kind||':'||g,'{}'::jsonb
                from analysis_snapshot s cross join generate_series(1,30) g cross join (values('concept'),('relation'),('evidence')) k(kind)
                """);
        jdbc.execute("analyze");
        UUID note = UUID.randomUUID();
        for (String field : List.of("KEYWORDS", "NOTES")) {
            String sql = ((String) ReflectionTestUtils.getField(ReminderSourceRepository.class, field))
                    .replace(":user", "'" + userId + "'::uuid").replace("(:notes)", "('" + note + "'::uuid)");
            List<String> plan = jdbc.execute((ConnectionCallback<List<String>>) connection -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("set enable_seqscan=off");
                    try (ResultSet rows = statement.executeQuery("explain " + sql)) {
                        List<String> lines = new ArrayList<>();
                        while (rows.next()) {
                            lines.add(rows.getString(1));
                        }
                        return lines;
                    } finally {
                        statement.execute("reset enable_seqscan");
                    }
                }
            });
            List<String> scans = plan.stream().filter(line -> line.contains(" on analysis_graph_item")).toList();
            assertFalse(scans.isEmpty(), field + "\n" + String.join("\n", plan));
            for (String scan : scans) {
                assertTrue(scan.contains(" using analysis_graph_item_job_id_snapshot_id_kind_external_ref_key on analysis_graph_item"),
                        field + "\n" + String.join("\n", plan));
            }
        }
    }

    // ---- 꺼진 계정 = 지금과 같음 ----

    @Test
    void 꺼진_계정의_기존_API_응답은_이_기능의_행이_있을_때와_없을_때_글자_그대로_같다() throws Exception {
        jdbc.update("update feature_flag set enabled=true where key='graph_v2'");
        UUID ds = topic("자료구조");
        UUID db = topic("데이터베이스");
        UUID old = note("해시 테이블 정리", ds, OLD);
        UUID now = note("인덱스", db, NOW);
        analyze(userId, old, BOTH);
        analyze(userId, now, BOTH);
        List<UUID> notes = List.of(old, now);

        stage(false, "developers");
        Map<String, String> baseline = snapshot(notes, ds);
        assertFalse(baseline.get("features").contains("reminder"));

        // 켜서 표시를 보고 그만 보기와 열람 기록을 남긴다
        stage(true, "all");
        assertEquals(1, reminders(now).path("items").size());
        call("POST", "/api/reminders/events", "{\"noteId\":\"" + now + "\",\"sourceNoteId\":\"" + old + "\",\"keywordKey\":\"해시 테이블\",\"type\":\"opened\"}")
                .andExpect(status().isNoContent());
        call("POST", "/api/reminders/dismissals", "{\"keywordKey\":\"해시 테이블\"}").andExpect(status().isNoContent());
        assertTrue(reminders(now).path("items").isEmpty());

        for (boolean enabled : new boolean[] {false, true}) {
            stage(enabled, "developers");
            assertSameBodies(baseline, snapshot(notes, ds), "enabled=" + enabled);
            assertEquals(1, jdbc.queryForObject("select count(*) from reminder_dismissal where user_id=?", Integer.class, userId));
            assertEquals(1, jdbc.queryForObject("select count(*) from reminder_event where user_id=?", Integer.class, userId));
        }
        // 켜진 계정은 같은 DB에서 기능 필드를 본다(위 비교가 헛돌지 않는다는 확인)
        stage(true, "all");
        assertNotEquals(baseline.get("features"), text(call("GET", "/api/features", null)));
    }

    // ---- 보조 ----

    private Map<String, String> snapshot(List<UUID> notes, UUID topic) throws Exception {
        var out = new LinkedHashMap<String, String>();
        out.put("features", text(call("GET", "/api/features", null)));
        out.put("notes", text(call("GET", "/api/notes", null)));
        out.put("topics", text(call("GET", "/api/topics", null)));
        out.put("graph", text(call("GET", "/api/graph", null)));
        out.put("topicGraph", text(call("GET", "/api/graph/topics", null)));
        out.put("topicGraphOne", text(call("GET", "/api/graph/topics/" + topic, null)));
        out.put("search", text(call("GET", "/api/graph/search?q=" + java.net.URLEncoder.encode("해시", StandardCharsets.UTF_8), null)));
        out.put("recommendations", text(call("GET", "/api/recommendations", null)));
        out.put("candidates", text(call("GET", "/api/candidates", null)));
        for (UUID note : notes) {
            out.put("note:" + note, text(call("GET", "/api/notes/" + note, null)));
            out.put("noteGraph:" + note, text(call("GET", "/api/notes/" + note + "/graph", null)));
            out.put("analysis:" + note, text(call("GET", "/api/notes/" + note + "/analysis", null)));
            out.put("reminders:" + note, text(call("GET", "/api/notes/" + note + "/reminders", null)));
        }
        return out;
    }

    private static void assertSameBodies(Map<String, String> expected, Map<String, String> actual, String label) {
        assertEquals(expected.keySet(), actual.keySet());
        for (String key : expected.keySet()) {
            String x = expected.get(key);
            String y = actual.get(key);
            if (x.equals(y)) {
                continue;
            }
            int at = 0;
            while (at < x.length() && at < y.length() && x.charAt(at) == y.charAt(at)) {
                at++;
            }
            fail(label + " " + key + " differs at " + at + ": expected ..." + x.substring(Math.max(0, at - 80), Math.min(x.length(), at + 160))
                    + " but was ..." + y.substring(Math.max(0, at - 80), Math.min(y.length(), at + 160)));
        }
    }

    private String text(ResultActions result) throws Exception {
        var response = result.andReturn().getResponse();
        return response.getStatus() + " " + response.getContentAsString(StandardCharsets.UTF_8);
    }

    private String text(UUID note) throws Exception {
        return call("GET", "/api/notes/" + note + "/reminders", null).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode reminders(UUID note) throws Exception {
        return json(call("GET", "/api/notes/" + note + "/reminders", null).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")));
    }

    private String source(UUID note) throws Exception {
        JsonNode items = reminders(note).path("items");
        return items.isEmpty() ? null : items.get(0).path("source").path("noteId").asString();
    }

    /** 수강 학기를 적은 최상위 주제. */
    private UUID topic(String name, int termYear, String term) throws Exception {
        return UUID.fromString(json(call("POST", "/api/topics", mapper.writeValueAsString(Map.of("name", name, "termYear", termYear, "term", term)))
                .andExpect(status().isCreated())).path("id").asString());
    }

    private void term(UUID topic, int termYear, String term) throws Exception {
        call("PATCH", "/api/topics/" + topic, mapper.writeValueAsString(Map.of("termYear", termYear, "term", term))).andExpect(status().isOk());
    }

    /** 주제 oldTopic에 예전 노트(OLD), nowTopic에 지금 노트(NOW)를 만들고 분석해 둔다. {예전 노트 id, 지금 노트 id}. */
    private UUID[] notes(UUID oldTopic, UUID nowTopic) throws Exception {
        UUID old = note("정리", oldTopic, OLD);
        UUID now = note("인덱스", nowTopic, NOW);
        analyze(userId, old, BOTH);
        analyze(userId, now, BOTH);
        return new UUID[] {old, now};
    }

    /** {@link #notes}의 지금 노트 id. */
    private UUID pair(UUID oldTopic, UUID nowTopic) throws Exception {
        return notes(oldTopic, nowTopic)[1];
    }

    /** 운영 설정으로 본 지금 노트의 표시 하나의 timing. 표시가 없으면 null. */
    private String timing(UUID now) throws Exception {
        JsonNode items = reminders(now).path("items");
        assertTrue(items.size() <= 1, items.toString());
        return items.isEmpty() ? null : items.get(0).path("timing").asString();
    }

    /** 다른 주제의 예전 노트와 지금 노트를 하나씩 만들고 분석해 둔다. 지금 노트 id. */
    private UUID seedPair() throws Exception {
        UUID old = note("정리", topic("자료구조"), OLD);
        UUID now = note("인덱스", topic("데이터베이스"), NOW);
        analyze(userId, old, BOTH);
        analyze(userId, now, BOTH);
        return now;
    }

    private UUID otherNote(String title, UUID topic, String body) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("title", title);
        fields.put("topicId", topic);
        fields.put("body", body);
        return UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(fields), otherBearer).andExpect(status().isCreated()))
                .path("id").asString());
    }

    private UUID childTopic(String name, UUID parent) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.put("parentId", parent);
        return UUID.fromString(json(call("POST", "/api/topics", mapper.writeValueAsString(fields)).andExpect(status().isCreated())).path("id").asString());
    }

    private void edit(UUID note, String title, String body, int version) throws Exception {
        call("PUT", "/api/notes/" + note, mapper.writeValueAsString(Map.of("title", title, "body", body, "version", version))).andExpect(status().isOk());
    }

    private void createdAt(UUID note, long epochSecond) {
        jdbc.update("update note set created_at=? where id=?", Timestamp.from(Instant.ofEpochSecond(epochSecond)), note);
    }

    private static List<String> fields(JsonNode node) {
        var out = new ArrayList<String>();
        node.propertyNames().forEach(out::add);
        return out;
    }

    /** 노트 하나만 본 성공한 분석 작업. 키워드마다 지금 본문에서 글자 그대로 같은 곳을 모두 언급으로 둔다. */
    private UUID analyze(UUID user, UUID note, String... labels) {
        UUID job = job(user, note, Instant.now());
        snapshot(user, job, note, labels);
        return job;
    }

    private UUID job(UUID user, UUID note, Instant created) {
        UUID id = UUID.randomUUID();
        int version = jdbc.queryForObject("select version from note where id=?", Integer.class, note);
        jdbc.update("insert into analysis_job(id,note_id,note_version,status,extractor,user_id,lifecycle_state,created_at) values(?,?,?,'succeeded','fixture',?,'succeeded',?)",
                id, note, version, user, Timestamp.from(created));
        return id;
    }

    /** 노트의 지금 제목·본문·version으로 snapshot을 만들고 키워드마다 개념 항목을 넣는다. */
    private UUID snapshot(UUID user, UUID job, UUID note, String[] labels) {
        UUID id = UUID.randomUUID();
        Map<String, Object> row = jdbc.queryForMap("select title,body,version from note where id=?", note);
        String body = (String) row.get("body");
        jdbc.update("""
                insert into analysis_snapshot(id,user_id,job_id,note_id,original_note_id,note_version,input_revision,title,body,body_sha256)
                values(?,?,?,?,?,?,0,?,?,?)
                """, id, user, job, note, note, row.get("version"), row.get("title"), body, AiResponseValidator.hash(body));
        for (String label : labels) {
            item(user, job, id, concept(label, body, null));
        }
        return id;
    }

    private ObjectNode concept(String label, String body, String origin) {
        ObjectNode value = mapper.createObjectNode();
        value.put("id", UUID.nameUUIDFromBytes(label.getBytes(StandardCharsets.UTF_8)).toString());
        value.put("label", label);
        ArrayNode mentions = value.putArray("mentions");
        for (int at = body.indexOf(label); at >= 0 && !label.isEmpty(); at = body.indexOf(label, at + 1)) {
            mentions.addObject().put("surface", label).put("startOffset", at).put("endOffset", at + label.length());
        }
        value.putArray("aliases");
        if (origin != null) {
            value.put("origin", origin);
        }
        return value;
    }

    private void item(UUID user, UUID job, UUID snapshot, ObjectNode value) {
        item(user, job, snapshot, UUID.randomUUID(), value);
    }

    /** 항목 id를 정해 넣는다. 같은 키의 항목을 합칠 때 이름은 id가 앞선 항목의 것이다. */
    private void item(UUID user, UUID job, UUID snapshot, UUID id, ObjectNode value) {
        jdbc.update("insert into analysis_graph_item(id,user_id,job_id,snapshot_id,kind,external_ref,value) values(?,?,?,?,'concept',?,cast(? as jsonb))",
                id, user, job, snapshot, "c:" + value.path("label").asString(), value.toString());
    }
}
