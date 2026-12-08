package com.example.capstone.reminder;

import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 기준 일치 시험의 공통 부분(#210, #243): 고정 입력(src/test/resources/reminder/parity/)을 읽고, 지어낸 주제·노트를 API로 만들고 분석 결과를 표에 넣고,
 * 기대 파일의 경우마다 조회 결과를 순서까지 대조한다. 고정 입력은 AI 저장소의 것과 같고 여기서 고치지 않는다.
 */
abstract class ReminderParitySupport extends ApiIntegrationSupport {
    protected JsonNode fixture(String name) throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/reminder/parity/" + name)) {
            return mapper.readTree(in);
        }
    }

    /** 주제(학기 포함)와 노트를 만들고 분석 결과를 넣는다. 노트 id는 고정 입력의 것이다. 만든 노트 id를 고정 입력 순서로 준다. */
    protected List<UUID> seed() throws Exception {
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

    /** 노트의 조회 API 응답. */
    protected JsonNode api(String noteId) {
        try {
            return json(call("GET", "/api/notes/" + noteId + "/reminders", null).andExpect(status().isOk()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 기대 파일의 경우마다 그만 보기를 맞춰 두고, 노트의 조회 결과(응답 JSON)를 fetch로 받아 대조한다. 대조한 경우 수를 준다. */
    protected int assertCases(String expectedFile, Function<String, JsonNode> fetch) throws Exception {
        int shown = 0;
        int cases = 0;
        for (JsonNode c : fixture(expectedFile).path("cases")) {
            String label = c.path("noteId").asString();
            jdbc.update("delete from reminder_dismissal where user_id=?", userId);
            for (JsonNode key : c.path("dismissed")) {
                call("POST", "/api/reminders/dismissals", mapper.writeValueAsString(Map.of("keywordKey", key.asString()))).andExpect(status().isNoContent());
            }
            JsonNode body = fetch.apply(label);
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
        assertTrue(shown > 0);
        return cases;
    }

    /** 노트 하나만 본 성공한 분석. 개념 항목은 고정 입력의 순서대로 id를 매긴다. */
    protected void analyze(UUID note, JsonNode concepts) {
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
