package com.example.capstone.mcp;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** 강의자료 정리 도구(BE #181): get_writing_guide, check_note_markdown, save_lecture_notes, organize_lecture 프롬프트. */
@SpringBootTest(properties = {"capstone.mcp.enabled=true", "capstone.mcp.write-enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class McpLectureToolsIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    private static final String BODY = "## 개념\n\nregular expression은 $a^*$처럼 언어를 나타낸다.\n";

    private static Map<String, Object> draft(String title, String body) {
        return Map.of("title", title, "body", body);
    }

    private Map<String, Object> save(String subject, Object... extra) {
        Map<String, Object> args = new HashMap<>();
        args.put("subject", subject);
        args.put("sourceFileName", "Lec03_RegEx.pdf");
        args.put("notes", List.of(draft("Regular Expression", BODY)));
        for (int i = 0; i < extra.length; i += 2) {
            args.put((String) extra[i], extra[i + 1]);
        }
        return args;
    }

    private List<JsonNode> notesIn(UUID topicId) throws Exception {
        List<JsonNode> list = new java.util.ArrayList<>();
        json(call("GET", "/api/notes?topicId=" + topicId + "&sort=title", null)).path("notes").forEach(list::add);
        return list;
    }

    private String body(String id) throws Exception {
        return json(call("GET", "/api/notes/" + id, null)).path("body").asString();
    }

    @Test
    void toolsAndPromptAreListed() throws Exception {
        List<String> names = new java.util.ArrayList<>();
        rpc(bearer, "tools/list", Map.of()).path("result").path("tools").forEach(t -> names.add(t.path("name").asString()));
        assertThat(names).containsExactly("list_topics", "search_notes", "get_note", "get_writing_guide",
                "check_note_markdown", "create_note", "update_note", "rename_note", "save_lecture_notes", "create_topic",
                "move_notes", "request_recommendations", "get_recommendations");

        JsonNode prompts = rpc(bearer, "prompts/list", Map.of()).path("result").path("prompts");
        assertThat(prompts).hasSize(1);
        assertThat(prompts.get(0).path("name").asString()).isEqualTo("organize_lecture");

        JsonNode prompt = rpc(bearer, "prompts/get", Map.of("name", "organize_lecture",
                "arguments", Map.of("subject", "형식언어", "lectureNumber", "3"))).path("result");
        String text = prompt.path("messages").get(0).path("content").path("text").asString();
        assertThat(text).contains("과목: 형식언어", "강의 번호: 3", "save_lecture_notes", "aligned");
    }

    @Test
    void guideIsServedWithVersion() throws Exception {
        JsonNode result = callTool("get_writing_guide", Map.of("kind", "lecture_notes"));
        assertThat(result.path("isError").asBoolean()).isFalse();
        JsonNode guide = result.path("structuredContent");
        assertThat(guide.path("guideVersion").asString()).hasSize(12);
        assertThat(guide.path("guide").asString()).contains("save_lecture_notes", "> [!NOTE]", "\\vert");
        assertThat(callTool("get_writing_guide", Map.of()).path("structuredContent").path("kind").asString())
                .isEqualTo("lecture_notes");
    }

    @Test
    void checkByBodyAndByNote() throws Exception {
        JsonNode body = callTool("check_note_markdown", Map.of("body", "# 제목\n확률 α\n")).path("structuredContent");
        assertThat(body.path("mode").asString()).isEqualTo("body");
        assertThat(body.path("errorCount").asInt()).isEqualTo(2);
        assertThat(body.path("issues").get(0).path("severity").asString()).isEqualTo("error");

        UUID plain = note("메모", null, "그냥 메모");
        JsonNode full = callTool("check_note_markdown", Map.of("noteId", plain.toString())).path("structuredContent");
        assertThat(full.path("mode").asString()).isEqualTo("full_note");
        assertThat(full.path("issues").get(0).path("rule").asString()).isEqualTo("missing_source");

        JsonNode both = callTool("check_note_markdown", Map.of("body", "x", "noteId", plain.toString()));
        assertThat(both.path("structuredContent").path("error").path("code").asString()).isEqualTo("VALIDATION_FAILED");
        JsonNode foreign = callTool(otherBearer, "check_note_markdown", Map.of("noteId", plain.toString()));
        assertThat(foreign.path("structuredContent").path("error").path("code").asString()).isEqualTo("NOT_FOUND");
    }

    @Test
    void savesNotesTopicAndIndexInOneCall() throws Exception {
        JsonNode dry = callTool("save_lecture_notes", save("형식언어", "lectureNumber", 3, "dryRun", true));
        assertThat(dry.path("isError").asBoolean()).isFalse();
        JsonNode planned = dry.path("structuredContent");
        assertThat(planned.path("saved").asBoolean()).isFalse();
        assertThat(planned.path("topic").path("id").isNull()).isTrue();
        assertThat(planned.path("notes").get(0).path("title").asString()).isEqualTo("03 Regular Expression");
        assertThat(json(call("GET", "/api/topics", null)).path("topics")).isEmpty();

        JsonNode first = callTool("save_lecture_notes", save("형식언어", "lectureNumber", 3)).path("structuredContent");
        assertThat(first.path("saved").asBoolean()).isTrue();
        assertThat(first.path("topic").path("created").asBoolean()).isTrue();
        assertThat(first.path("index").path("action").asString()).isEqualTo("skipped");
        String firstId = first.path("notes").get(0).path("id").asString();
        assertThat(body(firstId)).startsWith("> 원본: Lec03_RegEx.pdf\n\n## 개념");
        UUID topicId = UUID.fromString(first.path("topic").path("id").asString());

        // 번호 생략: 마지막 번호(3) 다음, 노트가 여럿이면 04-1, 04-2. 노트가 2개를 넘으니 목차를 만든다.
        JsonNode second = callTool("save_lecture_notes", save("  형식언어 ", "sourceFileName", "Lec04.pdf",
                "notes", List.of(draft("NFA", BODY), draft("DFA", BODY)))).path("structuredContent");
        assertThat(second.path("topic").path("id").asString()).isEqualTo(topicId.toString());
        assertThat(second.path("lectureNumber").asInt()).isEqualTo(4);
        assertThat(second.path("notes").get(1).path("title").asString()).isEqualTo("04-2 DFA");
        assertThat(second.path("index").path("action").asString()).isEqualTo("created");
        String index = body(second.path("index").path("id").asString());
        assertThat(index).startsWith("> [!NOTE]\n").doesNotContain("# 00 목차");
        assertThat(index).contains("[03 Regular Expression](capsnote:note/" + firstId + ")");
        JsonNode savedCheck = callTool("check_note_markdown", Map.of("noteId", firstId)).path("structuredContent");
        assertThat(savedCheck.path("errorCount").asInt()).isZero();
        assertThat(index.indexOf("03 Regular")).isLessThan(index.indexOf("04-1 NFA"));
        assertThat(index.indexOf("04-1 NFA")).isLessThan(index.indexOf("04-2 DFA"));
        assertThat(notesIn(topicId)).hasSize(4);

        JsonNode third = callTool("save_lecture_notes", save("형식언어", "lectureNumber", 1,
                "sourceFileName", "Lec01.pdf", "notes", List.of(draft("Intro", BODY)))).path("structuredContent");
        assertThat(third.path("index").path("action").asString()).isEqualTo("updated");
        String updated = body(third.path("index").path("id").asString());
        assertThat(updated.indexOf("01 Intro")).isLessThan(updated.indexOf("03 Regular"));
    }

    @Test
    void errorsAndDuplicatesSaveNothing() throws Exception {
        JsonNode bad = callTool("save_lecture_notes", save("운영체제", "notes",
                List.of(draft("Process", BODY), draft("Thread", "## 스레드\n확률 α\n"))));
        assertThat(bad.path("isError").asBoolean()).isTrue();
        assertThat(bad.path("structuredContent").path("saved").asBoolean()).isFalse();
        assertThat(bad.path("structuredContent").path("errorCount").asInt()).isEqualTo(1);
        assertThat(bad.path("structuredContent").path("notes").get(1).path("issues").get(0).path("rule").asString())
                .isEqualTo("unicode_math_symbol");
        assertThat(json(call("GET", "/api/topics", null)).path("topics")).isEmpty();

        UUID topicId = topic("운영체제");
        UUID taken = note("02-2 Thread", topicId, "기존");
        JsonNode duplicate = callTool("save_lecture_notes", save("운영체제", "lectureNumber", 2,
                "notes", List.of(draft("Process", BODY), draft("Thread", BODY))));
        JsonNode error = duplicate.path("structuredContent").path("error");
        assertThat(error.path("code").asString()).isEqualTo("NOTE_TITLE_TAKEN");
        assertThat(error.path("details").path("existing").get(0).path("id").asString()).isEqualTo(taken.toString());
        assertThat(notesIn(topicId)).hasSize(1);

        JsonNode numbered = callTool("save_lecture_notes", save("운영체제", "notes", List.of(draft("05 Deadlock", BODY))));
        assertThat(numbered.path("structuredContent").path("error").path("details").path("fields").get(0)
                .path("reason").asString()).isEqualTo("number_prefix");
    }

    @Test
    void topicChoiceRespectsOwnershipAndParent() throws Exception {
        UUID semester = topic("2학년 2학기");
        JsonNode child = callTool("save_lecture_notes", save("자료구조", "parentTopicId", semester.toString()))
                .path("structuredContent");
        JsonNode topics = json(call("GET", "/api/topics", null)).path("topics");
        JsonNode created = null;
        for (JsonNode topic : topics) {
            if (topic.path("id").asString().equals(child.path("topic").path("id").asString())) created = topic;
        }
        assertThat(created).isNotNull();
        assertThat(created.path("parentId").asString()).isEqualTo(semester.toString());

        JsonNode byId = callTool("save_lecture_notes", save(null, "topicId", semester.toString())).path("structuredContent");
        assertThat(byId.path("topic").path("name").asString()).isEqualTo("2학년 2학기");

        JsonNode foreign = callTool(otherBearer, "save_lecture_notes", save(null, "topicId", semester.toString()));
        assertThat(foreign.path("structuredContent").path("error").path("code").asString()).isEqualTo("NOT_FOUND");
        JsonNode foreignParent = callTool(otherBearer, "save_lecture_notes",
                save("남의 과목", "parentTopicId", semester.toString()));
        assertThat(foreignParent.path("structuredContent").path("error").path("code").asString()).isEqualTo("NOT_FOUND");
    }
}
