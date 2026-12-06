package com.example.capstone.reminder;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 전에 배운 내용 알림의 기준 일치(#210). 실험(AI experiments/reminder/criteria.py)이 지어낸 노트 38개로 낸 결과(expected.json)를
 * 조회 API가 같은 순서로 내는지 본다. 고정 입력(notes.json, config.json, expected.json)은 실험 저장소의 것과 같고, 여기서 고치지 않는다.
 * 분석 결과(작업·snapshot·개념 항목)는 분석 작업이 쓰는 표에 직접 넣고, 노트·주제·그만 보기는 API로 만든다.
 */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ReminderParityIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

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
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='reminder'");
        Map<String, UUID> topics = new HashMap<>();
        Map<String, UUID> notes = new HashMap<>();   // 고정 입력의 노트 id → 만든 노트 id
        for (JsonNode n : fixture("notes.json")) {
            UUID topic = null;
            if (!n.path("topic").isNull()) {
                String key = n.path("topic").asString();
                if (!topics.containsKey(key)) {
                    topics.put(key, topic(n.path("topicName").asString()));
                }
                topic = topics.get(key);
            }
            UUID id = note(n.path("title").asString(), topic, n.path("body").asString());
            // 같은 점수에서는 노트 id 순으로 고르므로 고정 입력의 id를 그대로 쓴다(분석 결과를 넣기 전이라 딸린 행이 없다)
            jdbc.update("update note set id=? where id=?", UUID.fromString(n.path("id").asString()), id);
            id = UUID.fromString(n.path("id").asString());
            notes.put(n.path("id").asString(), id);
            jdbc.update("update note set created_at=? where id=?", Timestamp.from(Instant.ofEpochSecond(n.path("when").asLong())), id);
            analyze(id, n.path("concepts"));
        }

        int shown = 0;
        for (JsonNode c : fixture("expected.json").path("cases")) {
            String label = c.path("noteId").asString();
            jdbc.update("delete from reminder_dismissal where user_id=?", userId);
            for (JsonNode key : c.path("dismissed")) {
                call("POST", "/api/reminders/dismissals", mapper.writeValueAsString(Map.of("keywordKey", key.asString()))).andExpect(status().isNoContent());
            }
            JsonNode body = json(call("GET", "/api/notes/" + notes.get(label) + "/reminders", null).andExpect(status().isOk()));
            JsonNode items = body.path("items");
            JsonNode marks = c.path("marks");
            assertEquals(marks.size(), items.size(), label);
            for (int i = 0; i < marks.size(); i++) {
                JsonNode m = marks.get(i);
                JsonNode item = items.get(i);
                String at = label + "#" + i;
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
        }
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
