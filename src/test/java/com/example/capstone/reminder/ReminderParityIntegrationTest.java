package com.example.capstone.reminder;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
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
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.service.ReminderService;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 전에 배운 내용 알림의 기준 일치(#210). 실험(AI experiments/reminder/criteria.py)이 지어낸 노트 42개로 낸 결과(expected.json)를
 * 조회 API가 같은 순서로 내는지 본다. 고정 입력(topics.json, notes.json, config.json, expected.json)은 실험 저장소의 것과 같고, 여기서 고치지 않는다.
 * 주제(수강 학기 포함)·노트·그만 보기는 API로 만들고, 분석 결과(작업·snapshot·개념 항목)는 분석 작업이 쓰는 표에 직접 넣는다.
 * notes.json의 when은 그 노트의 최상위 주제의 학기 순번이고, 서버가 주제의 학기로 같은 값을 채우는지도 본다.
 */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ReminderParityIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired
    ReminderService reminders;

    private JsonNode fixture(String name) throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/reminder/parity/" + name)) {
            return mapper.readTree(in);
        }
    }

    @Test
    void 서버의_기준_설정은_실험의_설정과_값이_같다() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/reminder/criteria.json")) {
            assertEquals(fixture("config.json"), mapper.readTree(in));
        }
    }

    @Test
    void 조회_결과는_실험의_기대값과_순서까지_같다() throws Exception {
        List<UUID> notes = seed();
        // 노트를 만든 시각은 API가 정한 그대로다(모두 몇 초 안). 시점은 작성 시각이 아니라 주제의 학기로 정한다
        assertWhen();
        assertCases();
        assertEquals(42, notes.size());
    }

    @Test
    void 노트_작성_시각을_뒤섞어도_결과가_같다() throws Exception {
        List<UUID> notes = seed();
        // 학기가 늦은 과목의 노트일수록 먼저 쓴 것으로 하고, 같은 학기 안에서도 순서를 섞는다. 작성 시각으로 가리면 많은 표시가 빠진다
        List<UUID> shuffled = new ArrayList<>(notes);
        Collections.shuffle(shuffled, new Random(210));
        List<JsonNode> fixtures = new ArrayList<>();
        fixture("notes.json").forEach(fixtures::add);
        Map<UUID, Long> term = new HashMap<>();
        for (JsonNode n : fixtures) {
            term.put(UUID.fromString(n.path("id").asString()), n.path("when").isNull() ? null : n.path("when").asLong());
        }
        shuffled.sort(Comparator.comparing((UUID id) -> term.get(id), Comparator.nullsFirst(Comparator.<Long>reverseOrder())));
        long at = 1_700_000_000L;
        for (UUID id : shuffled) {
            jdbc.update("update note set created_at=? where id=?", Timestamp.from(Instant.ofEpochSecond(at)), id);
            at += 30L * 86_400;
        }
        assertWhen();
        assertCases();
    }

    /** 주제(학기 포함)와 노트를 만들고 분석 결과를 넣는다. 노트 id는 고정 입력의 것이다. 만든 노트 id를 고정 입력 순서로 준다. */
    private List<UUID> seed() throws Exception {
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='reminder'");
        // 같은 컨테이너의 다른 테스트가 같은 id의 노트를 만들었으면 지운다(노트 id는 사용자와 무관하게 하나다)
        for (JsonNode n : fixture("notes.json")) {
            jdbc.update("delete from note where id=?", UUID.fromString(n.path("id").asString()));
        }
        Map<String, UUID> topics = new HashMap<>();   // 고정 입력의 주제 id → 만든 주제 id
        for (JsonNode t : fixture("topics.json")) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("name", t.path("name").asString());
            if (!t.path("termYear").isNull()) {
                fields.put("termYear", t.path("termYear").asInt());
                fields.put("term", t.path("term").asString());
            }
            JsonNode created = json(call("POST", "/api/topics", mapper.writeValueAsString(fields)).andExpect(status().isCreated()));
            topics.put(t.path("id").asString(), UUID.fromString(created.path("id").asString()));
        }
        List<UUID> out = new ArrayList<>();
        for (JsonNode n : fixture("notes.json")) {
            UUID topic = n.path("topic").isNull() ? null : Objects.requireNonNull(topics.get(n.path("topic").asString()), n.path("topic").asString());
            UUID id = note(n.path("title").asString(), topic, n.path("body").asString());
            // 같은 점수에서는 노트 id 순으로 고르므로 고정 입력의 id를 그대로 쓴다(분석 결과를 넣기 전이라 딸린 행이 없다)
            UUID fixed = UUID.fromString(n.path("id").asString());
            jdbc.update("update note set id=? where id=?", fixed, id);
            analyze(fixed, n.path("concepts"));
            out.add(fixed);
        }
        return out;
    }

    /** 서버가 세는 데 쓰는 노트의 시점이 고정 입력의 when(최상위 주제의 학기 순번, 없으면 null)과 같다. */
    private void assertWhen() throws Exception {
        Map<String, Long> server = new HashMap<>();
        for (ReminderCriteria.Keys keys : reminders.summaries(userId)) {
            server.put(keys.id(), keys.when());
        }
        JsonNode notes = fixture("notes.json");
        assertEquals(notes.size(), server.size());
        for (JsonNode n : notes) {
            String id = n.path("id").asString();
            assertTrue(server.containsKey(id), id);
            assertEquals(n.path("when").isNull() ? null : n.path("when").asLong(), server.get(id), id);
        }
    }

    /** expected.json의 경우마다 그만 보기를 맞춰 두고 조회 결과를 대조한다. */
    private void assertCases() throws Exception {
        int shown = 0;
        int cases = 0;
        for (JsonNode c : fixture("expected.json").path("cases")) {
            String label = c.path("noteId").asString();
            jdbc.update("delete from reminder_dismissal where user_id=?", userId);
            for (JsonNode key : c.path("dismissed")) {
                call("POST", "/api/reminders/dismissals", mapper.writeValueAsString(Map.of("keywordKey", key.asString()))).andExpect(status().isNoContent());
            }
            JsonNode body = json(call("GET", "/api/notes/" + label + "/reminders", null).andExpect(status().isOk()));
            JsonNode items = body.path("items");
            JsonNode marks = c.path("marks");
            String at0 = label + " dismissed=" + c.path("dismissed");
            assertEquals(marks.size(), items.size(), at0 + " " + items);
            for (int i = 0; i < marks.size(); i++) {
                JsonNode m = marks.get(i);
                JsonNode item = items.get(i);
                String at = at0 + "#" + i;
                assertEquals(m.path("key").asString(), item.path("keywordKey").asString(), at);
                assertEquals(m.path("label").asString(), item.path("keyword").asString(), at);
                assertEquals(m.path("timing").asString(), item.path("timing").asString(), at);
                assertEquals(m.path("current").path("start").asInt(), item.path("startOffset").asInt(), at);
                assertEquals(m.path("current").path("end").asInt(), item.path("endOffset").asInt(), at);
                assertEquals(m.path("current").path("surface").asString(), item.path("surface").asString(), at);
                JsonNode source = item.path("source");
                assertEquals(m.path("source").path("noteId").asString(), source.path("noteId").asString(), at);
                JsonNode sentence = m.path("source").path("sentence");
                assertEquals(sentence.path("start").asInt(), source.path("startOffset").asInt(), at);
                assertEquals(sentence.path("end").asInt(), source.path("endOffset").asInt(), at);
                assertEquals(sentence.path("text").asString(), source.path("quote").asString(), at);
            }
            shown += marks.size();
            cases++;
        }
        jdbc.update("delete from reminder_dismissal where user_id=?", userId);
        assertEquals(51, cases);
        assertTrue(shown > 0);
    }

    /** 노트 하나만 본 성공한 분석. 개념 항목은 고정 입력의 순서대로 id를 매긴다. */
    private void analyze(UUID note, JsonNode concepts) {
        UUID job = UUID.randomUUID();
        UUID snapshot = UUID.randomUUID();
        Map<String, Object> row = jdbc.queryForMap("select title,body,version from note where id=?", note);
        String body = (String) row.get("body");
        jdbc.update("insert into analysis_job(id,note_id,note_version,status,extractor,user_id,lifecycle_state,created_at) values(?,?,?,'succeeded','fixture',?,'succeeded',?)",
                job, note, row.get("version"), userId, Timestamp.from(Instant.now()));
        jdbc.update("""
                insert into analysis_snapshot(id,user_id,job_id,note_id,original_note_id,note_version,input_revision,title,body,body_sha256)
                values(?,?,?,?,?,?,0,?,?,?)
                """, snapshot, userId, job, note, note, row.get("version"), row.get("title"), body, AiResponseValidator.hash(body));
        for (JsonNode concept : concepts) {
            ObjectNode value = mapper.createObjectNode();
            value.put("id", UUID.randomUUID().toString());
            value.put("label", concept.path("label").asString());
            var mentions = value.putArray("mentions");
            for (JsonNode m : concept.path("mentions")) {
                mentions.addObject().put("surface", m.path("surface").asString()).put("startOffset", m.path("start").asInt()).put("endOffset", m.path("end").asInt());
            }
            value.putArray("aliases");
            jdbc.update("insert into analysis_graph_item(id,user_id,job_id,snapshot_id,kind,external_ref,value) values(?,?,?,?,'concept',?,cast(? as jsonb))",
                    UUID.randomUUID(), userId, job, snapshot, "c:" + concept.path("label").asString(), value.toString());
        }
    }
}
