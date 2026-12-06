package com.example.capstone.mcp;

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

/** 연결된 노트(#216)는 MCP의 고치기·이름 바꾸기·옮기기에서도 NOTE_READ_ONLY로 거절된다. version이 틀려도 읽기 전용이 먼저다. */
@SpringBootTest(properties = {"capstone.mcp.enabled=true", "capstone.mcp.write-enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class McpLinkedNoteReadOnlyIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Test
    void 연결된_노트는_도구로_고치거나_옮길_수_없다() throws Exception {
        UUID target = topic("옮길 곳");
        UUID linked = note("연결된 노트", null, "바깥에서 온 본문");
        UUID link = UUID.randomUUID();
        jdbc.update("insert into note_link(id,user_id,kind,name) values(?,?,'folder','학교 노트')", link, userId);
        jdbc.update("update note set source='folder',link_id=?,external_path='연결된 노트.md',external_sha256=repeat('a',64) where id=?", link, linked);

        for (JsonNode result : List.of(
                callTool("update_note", Map.of("noteId", linked.toString(), "title", "새 제목", "body", "새 본문", "version", 0)),
                callTool("rename_note", Map.of("noteId", linked.toString(), "title", "새 제목", "version", 5)))) {
            assertThat(result.path("isError").asBoolean()).isTrue();
            JsonNode error = result.path("structuredContent").path("error");
            assertThat(error.path("code").asString()).isEqualTo("NOTE_READ_ONLY");
            assertThat(error.path("retryable").asBoolean()).isFalse();
        }
        JsonNode moved = callTool("move_notes", Map.of("noteIds", List.of(linked.toString()), "topicId", target.toString()));
        assertThat(moved.path("structuredContent").path("moved")).isEmpty();
        assertThat(moved.path("structuredContent").path("failed").get(0).path("code").asString()).isEqualTo("NOTE_READ_ONLY");

        JsonNode note = json(call("GET", "/api/notes/" + linked, null));
        assertThat(note.path("title").asString()).isEqualTo("연결된 노트");
        assertThat(note.path("version").asInt()).isZero();
        assertThat(note.path("topicId").isNull()).isTrue();
    }
}
