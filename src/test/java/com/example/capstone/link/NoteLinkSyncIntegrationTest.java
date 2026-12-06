package com.example.capstone.link;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import tools.jackson.databind.JsonNode;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 폴더 연결과 동기화 세 단계(#216, docs #63). 지어낸 파일 목록만 쓴다.
 * 한도는 작게 잡았다: 요청당 파일 6개, 요청 200,000바이트, 연결당 노트 8개, 폴더 3단계, 요청당 새 주제 4개, 계정의 주제 6개, 계정의 연결된 노트 12개.
 */
@SpringBootTest(properties = {"capstone.developer.emails=dev@example.com", "capstone.note-link.max-files-per-request=6",
        "capstone.note-link.max-request-bytes=200000", "capstone.note-link.max-notes=8", "capstone.note-link.max-folder-depth=3",
        "capstone.note-link.max-new-topics-per-request=4", "capstone.note-link.max-topics=6", "capstone.note-link.max-account-notes=12"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class NoteLinkSyncIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @BeforeEach
    void flags() {
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='folder_link'");
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='connections_home'");
    }

    @Test
    void 꺼진_계정은_만드는_요청이_모두_404이고_목록은_준다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='folder_link'");
        call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"새 연결\"}").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        // 본문이 틀려도 404다.
        call("POST", "/api/note-links", "not json").andExpect(status().isNotFound());
        call("POST", "/api/note-links/" + link + "/syncs", null).andExpect(status().isNotFound());
        call("POST", files(link, sync), "{\"files\":[{\"path\":\"../x.md\"}]}").andExpect(status().isNotFound());
        call("POST", "/api/note-links/" + link + "/syncs/" + sync + "/finish", null).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isZero();
        JsonNode list = json(call("GET", "/api/note-links", null).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")));
        assertThat(list.path("links")).hasSize(1);

        // 개발자 계정만 단계에서는 다른 계정이 404다.
        jdbc.update("update feature_flag set enabled=true, audience='developers' where key='folder_link'");
        call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"새 연결\"}").andExpect(status().isNotFound());
        String developer = tokens.issue(users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now())).getId());
        call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"새 연결\"}", developer).andExpect(status().isCreated());
    }

    @Test
    void 연결을_만들고_목록은_만든_순서이며_열한번째는_409다() throws Exception {
        JsonNode created = json(call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"  학교 노트  \"}").andExpect(status().isCreated()));
        assertThat(created.path("kind").asString()).isEqualTo("folder");
        assertThat(created.path("name").asString()).isEqualTo("학교 노트");
        assertThat(created.path("noteCount").asInt()).isZero();
        assertThat(created.has("lastSyncedAt")).isTrue();
        assertThat(created.path("lastSyncedAt").isNull()).isTrue();
        call("POST", "/api/note-links", "{\"kind\":\"notion\",\"name\":\"x\"}").andExpect(status().isBadRequest());
        call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"   \"}").andExpect(status().isBadRequest());
        call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"" + "가".repeat(101) + "\"}").andExpect(status().isBadRequest());
        call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"x\",\"path\":\"/Users\"}").andExpect(status().isBadRequest());
        for (int i = 1; i < 10; i++) link("연결 " + i);
        call("POST", "/api/note-links", "{\"kind\":\"folder\",\"name\":\"열한째\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOTE_LINK_LIMIT_EXCEEDED"));
        JsonNode links = json(call("GET", "/api/note-links", null).andExpect(status().isOk())).path("links");
        assertThat(links).hasSize(10);
        assertThat(links.get(0).path("id").asString()).isEqualTo(created.path("id").asString());
        // 다른 사용자의 목록에는 나오지 않는다.
        assertThat(json(call("GET", "/api/note-links", null, otherBearer)).path("links")).isEmpty();
    }

    @Test
    void 처음_동기화는_하위_폴더를_주제로_만들고_다시_보내면_바뀌지_않은_노트는_그대로다() throws Exception {
        UUID existing = topic("운영체제");
        UUID link = link("학교 노트");
        UUID sync = start(link);
        JsonNode first = send(link, sync, List.of(
                file("운영체제/3주차 프로세스.md", "a", "# 프로세스\n문맥 교환"),
                file("네트워크/TCP/혼잡 제어.md", "b", "혼잡 창"),
                file("메모.txt", "c", "미분류 메모")));
        assertThat(statuses(first)).containsExactly("created", "created", "created");
        call("POST", finish(link, sync), null).andExpect(status().isOk());

        UUID process = noteId(first, 0), congestion = noteId(first, 1), memo = noteId(first, 2);
        // 같은 이름의 주제가 있으면 그것을 쓴다. 더 깊은 폴더는 하위 주제다. 바로 아래 파일은 미분류다.
        assertThat(topicOf(process)).isEqualTo(existing);
        UUID network = jdbc.queryForObject("select id from topic where user_id=? and parent_id is null and name='네트워크'", UUID.class, userId);
        UUID tcp = jdbc.queryForObject("select id from topic where user_id=? and parent_id=? and name='TCP'", UUID.class, userId, network);
        assertThat(topicOf(congestion)).isEqualTo(tcp);
        assertThat(topicOf(memo)).isNull();
        assertThat(jdbc.queryForObject("select color_slot from topic where id=?", Integer.class, network)).isNotNull();
        assertThat(jdbc.queryForObject("select title from note where id=?", String.class, process)).isEqualTo("3주차 프로세스");

        UUID again = start(link);
        JsonNode second = send(link, again, List.of(
                file("운영체제/3주차 프로세스.md", "a", "# 프로세스\n문맥 교환"),
                manifest("네트워크/TCP/혼잡 제어.md", "b"),
                manifest("메모.txt", "c")));
        assertThat(statuses(second)).containsExactly("unchanged", "unchanged", "unchanged");
        assertThat(noteId(second, 0)).isEqualTo(process);
        call("POST", finish(link, again), null).andExpect(status().isOk());
        for (UUID note : List.of(process, congestion, memo)) {
            assertThat(jdbc.queryForObject("select version from note where id=?", Integer.class, note)).isZero();
        }
        assertThat(jdbc.queryForObject("select count(*) from analysis_snapshot where user_id=?", Integer.class, userId)).isZero();
        // 동기화는 분석 작업을 만들지 않는다.
        assertThat(jdbc.queryForObject("select count(*) from analysis_job where user_id=?", Integer.class, userId)).isZero();
    }

    @Test
    void 바뀐_파일은_본문을_요청하고_받으면_version이_오르며_사라진_파일은_표시만_한다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        JsonNode first = send(link, sync, List.of(file("a.md", "a", "처음"), file("b.md", "b", "비"), file("c.md", "c", "씨")));
        UUID a = noteId(first, 0), b = noteId(first, 1), c = noteId(first, 2);
        call("POST", finish(link, sync), null).andExpect(status().isOk());

        UUID again = start(link);
        JsonNode manifest = send(link, again, List.of(manifest("a.md", "d"), manifest("b.md", "b")));
        assertThat(statuses(manifest)).containsExactly("needs_body", "unchanged");
        assertThat(manifest.path("results").get(0).has("noteId")).isFalse();
        JsonNode withBody = send(link, again, List.of(file("a.md", "d", "고친 본문")));
        assertThat(statuses(withBody)).containsExactly("updated");
        assertThat(noteId(withBody, 0)).isEqualTo(a);
        JsonNode linked = json(call("POST", finish(link, again), null).andExpect(status().isOk()));
        assertThat(linked.path("noteCount").asInt()).isEqualTo(3);
        assertThat(linked.path("missingCount").asInt()).isEqualTo(1);
        assertThat(linked.path("lastSyncedAt").isNull()).isFalse();

        JsonNode note = json(call("GET", "/api/notes/" + a, null).andExpect(status().isOk()));
        assertThat(note.path("version").asInt()).isEqualTo(1);
        assertThat(note.path("body").asString()).isEqualTo("고친 본문");
        assertThat(note.path("title").asString()).isEqualTo("a");
        JsonNode gone = json(call("GET", "/api/notes/" + c, null).andExpect(status().isOk()));
        assertThat(gone.path("externalMissing").asBoolean()).isTrue();
        assertThat(gone.path("version").asInt()).isZero();
        assertThat(json(call("GET", "/api/notes/" + b, null)).has("externalMissing")).isFalse();

        // 사라졌던 경로가 다시 오면 그 요청에서 바로 표시를 푼다.
        UUID third = start(link);
        send(link, third, List.of(manifest("c.md", "c")));
        assertThat(json(call("GET", "/api/notes/" + c, null)).has("externalMissing")).isFalse();
        // 끝내지 않은 동기화는 사라짐 표시를 붙이지 않는다.
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=? and external_missing", Integer.class, userId)).isZero();
    }

    @Test
    void 연결된_노트의_응답에만_새_필드가_오고_직접_쓴_노트는_그대로다() throws Exception {
        UUID manual = note("직접 쓴 노트", null, "본문");
        String before = call("GET", "/api/notes/" + manual, null).andReturn().getResponse().getContentAsString();
        UUID link = link("학교 노트");
        UUID sync = start(link);
        UUID linked = noteId(send(link, sync, List.of(file("과목/강의.md", "a", "연결된 본문"))), 0);
        assertThat(call("GET", "/api/notes/" + manual, null).andReturn().getResponse().getContentAsString()).isEqualTo(before);

        JsonNode note = json(call("GET", "/api/notes/" + linked, null).andExpect(status().isOk()));
        assertThat(note.path("source").asString()).isEqualTo("folder");
        assertThat(note.path("linkId").asString()).isEqualTo(link.toString());
        assertThat(note.path("externalPath").asString()).isEqualTo("과목/강의.md");
        assertThat(note.path("externalModifiedAt").asString()).isEqualTo("2026-11-20T08:14:00Z");
        assertThat(note.path("readOnly").asBoolean()).isTrue();
        assertThat(note.has("externalMissing")).isFalse();
        assertThat(note.has("example")).isFalse();
        for (JsonNode summary : json(call("GET", "/api/notes", null)).path("notes")) {
            if (summary.path("id").asString().equals(linked.toString())) {
                assertThat(summary.path("source").asString()).isEqualTo("folder");
                assertThat(summary.path("readOnly").asBoolean()).isTrue();
                assertThat(summary.has("externalModifiedAt")).isFalse();
            } else {
                assertThat(fields(summary)).containsExactly("id", "topicId", "title", "snippet", "version", "updatedAt");
            }
        }
    }

    @Test
    void 경로_형식이_틀리면_400이고_그_요청은_하나도_반영하지_않는다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        List<String> bad = List.of("../밖.md", "a/../b.md", "./a.md", "a\\b.md", "/절대.md", "폴더/", "a//b.md", "",
                "줄\n바꿈.md", "탭\t.md", "지움\u007f.md", "a/" + "가".repeat(256) + ".md", "가/".repeat(512) + "a.md");
        for (String path : bad) {
            Map<String, Object> ok = file("정상.md", "a", "본문");
            Map<String, Object> wrong = file(path, "b", "본문");
            call("POST", files(link, sync), body(List.of(ok, wrong))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("files[1].path"));
        }
        // 한 요청 안의 같은 경로는 NFC로 맞춘 뒤 본다.
        call("POST", files(link, sync), body(List.of(file("가.md", "a", "x"), file("가.md", "b", "y"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.details.fields[0].field").value("files[1].path"));
        call("POST", files(link, sync), "{\"files\":[{\"path\":\"a.md\",\"modifiedAt\":\"어제\",\"sha256\":\"" + sha("a") + "\"}]}")
                .andExpect(status().isBadRequest());
        call("POST", files(link, sync), "{\"files\":[{\"path\":\"a.md\",\"modifiedAt\":\"2026-11-20T08:14:00Z\",\"sha256\":\"ABC\"}]}")
                .andExpect(status().isBadRequest());
        call("POST", files(link, sync), "{\"files\":[]}").andExpect(status().isBadRequest());
        call("POST", files(link, sync), "{").andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isZero();
    }

    @Test
    void 받을_수_없는_파일은_그_파일만_넘기고_제목이_겹치면_번호를_붙인다() throws Exception {
        note("강의", null, "직접 쓴 같은 제목");
        note("가".repeat(198), null, "200자에 가까운 제목");
        UUID link = link("학교 노트");
        UUID sync = start(link);
        JsonNode first = send(link, sync, List.of(
                file(".obsidian/workspace.md", "a", "x"),
                file("그림.png", "b", "x"),
                file("가".repeat(51) + "/노트.md", "c", "x"),
                file("강의.md", "d", "연결된 첫째"),
                file("강의.txt", "e", "연결된 둘째"),
                file("가".repeat(198) + ".md", "f", "자리 없음")));
        assertThat(statuses(first)).containsExactly("skipped", "skipped", "skipped", "created", "created", "skipped");
        assertThat(reasons(first)).containsExactly("hidden", "unsupported_type", "invalid_name", null, null, "title_conflict");
        assertThat(jdbc.queryForObject("select title from note where id=?", String.class, noteId(first, 3))).isEqualTo("강의 (1)");
        assertThat(jdbc.queryForObject("select title from note where id=?", String.class, noteId(first, 4))).isEqualTo("강의 (2)");

        String huge = "a".repeat(50_001);
        JsonNode big = send(link, sync, List.of(file("긴 노트.md", "g", huge)));
        assertThat(statuses(big)).containsExactly("created");
        assertThat(big.path("results").get(0).path("tooLongToAnalyze").asBoolean()).isTrue();
        assertThat(first.path("results").get(3).has("tooLongToAnalyze")).isFalse();

        // 넘긴 경로도 본 경로로 쳐 끝낼 때 사라짐 표시가 붙지 않는다.
        call("POST", finish(link, sync), null).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=? and external_missing", Integer.class, userId)).isZero();
    }

    @Test
    void 글로_저장할_수_없는_본문은_그_파일만_넘기고_같은_요청의_다른_파일은_반영한다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        // UTF-16 파일을 UTF-8로 읽으면 글자마다 U+0000이 섞인다.
        JsonNode first = send(link, sync, List.of(
                file("정상.md", "a", "정상 본문"),
                file("utf16.txt", "b", "가\u0000나\u0000"),
                file("기존.md", "c", "처음")));
        assertThat(statuses(first)).containsExactly("created", "skipped", "created");
        assertThat(reasons(first)).containsExactly(null, "unsupported_type", null);
        assertThat(first.path("results").get(1).has("noteId")).isFalse();
        call("POST", finish(link, sync), null).andExpect(status().isOk());
        UUID existing = noteId(first, 2);

        // 이미 노트가 있던 경로면 노트를 그대로 두고 본 경로로 친다. 짝 없는 서로게이트(JSON의 \ud800)도 같다.
        UUID again = start(link);
        String request = body(List.of(file("기존.md", "d", "바뀜\u0000"), file("새 파일.md", "e", "LONE"), manifest("정상.md", "a")))
                .replace("LONE", "앞\\ud800뒤");
        JsonNode second = json(call("POST", files(link, again), request).andExpect(status().isOk()));
        assertThat(statuses(second)).containsExactly("skipped", "skipped", "unchanged");
        assertThat(reasons(second)).containsExactly("unsupported_type", "unsupported_type", null);
        assertThat(noteId(second, 0)).isEqualTo(existing);
        call("POST", finish(link, again), null).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select body from note where id=?", String.class, existing)).isEqualTo("처음");
        assertThat(jdbc.queryForObject("select version from note where id=?", Integer.class, existing)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=? and external_missing", Integer.class, userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isEqualTo(2);
    }

    @Test
    void 한도를_넘는_요청은_413이고_반영하지_않는다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        List<Map<String, Object>> seven = new ArrayList<>();
        for (int i = 0; i < 7; i++) seven.add(manifest("n" + i + ".md", "a" + i));
        call("POST", files(link, sync), body(seven)).andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("UPLOAD_LIMIT_EXCEEDED"));
        call("POST", files(link, sync), body(List.of(file("큰 요청.md", "a", "x".repeat(210_000))))).andExpect(status().isPayloadTooLarge());

        List<Map<String, Object>> six = new ArrayList<>();
        for (int i = 0; i < 6; i++) six.add(file("n" + i + ".md", "b" + i, "본문 " + i));
        send(link, sync, six);
        // 연결의 노트 한도는 8개다. 셋을 더 만들면 넘으므로 요청 전체가 반영되지 않는다.
        call("POST", files(link, sync), body(List.of(file("m1.md", "c1", "x"), file("m2.md", "c2", "x"), file("m3.md", "c3", "x"))))
                .andExpect(status().isPayloadTooLarge());
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isEqualTo(6);
        assertThat(statuses(send(link, sync, List.of(file("m1.md", "c1", "x"), file("m2.md", "c2", "x"))))).containsExactly("created", "created");
    }

    @Test
    void 다른_사용자의_연결과_끝났거나_바뀐_동기화는_거절한다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        send(link, sync, List.of(file("a.md", "a", "내 노트")));
        call("POST", "/api/note-links/" + link + "/syncs", null, otherBearer).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.message").value("연결을 찾을 수 없습니다."));
        call("POST", files(link, sync), body(List.of(file("a.md", "z", "남이 바꾼 본문"))), otherBearer).andExpect(status().isNotFound());
        call("POST", finish(link, sync), null, otherBearer).andExpect(status().isNotFound());
        call("POST", "/api/note-links/" + UUID.randomUUID() + "/syncs", null).andExpect(status().isNotFound());
        call("POST", "/api/note-links/not-a-uuid/syncs", null).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select body from note where user_id=?", String.class, userId)).isEqualTo("내 노트");
        assertThat(jdbc.queryForObject("select sync_id from note_link where id=?", UUID.class, link)).isEqualTo(sync);

        UUID newer = start(link);
        call("POST", files(link, sync), body(List.of(manifest("a.md", "a")))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOTE_LINK_SYNC_CONFLICT"));
        call("POST", finish(link, sync), null).andExpect(status().isConflict());
        call("POST", files(link, UUID.randomUUID()), body(List.of(manifest("a.md", "a")))).andExpect(status().isConflict());
        // 동기화 id가 틀리면 본문 형식보다 먼저 409다.
        call("POST", files(link, sync), "not json").andExpect(status().isConflict());
        call("POST", finish(link, newer), null).andExpect(status().isOk());
        call("POST", finish(link, newer), null).andExpect(status().isConflict());
    }

    @Test
    void 연결된_노트는_고치거나_옮길_수_없고_지울_수는_있으며_플래그를_꺼도_그대로다() throws Exception {
        UUID target = topic("옮길 곳");
        UUID link = link("학교 노트");
        UUID sync = start(link);
        JsonNode sent = send(link, sync, List.of(file("a.md", "a", "연결된 본문"), file("b.md", "b", "지울 노트")));
        UUID a = noteId(sent, 0), b = noteId(sent, 1);
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='folder_link'");
        // 읽기 전용은 version 비교보다 먼저다(틀린 version을 보내도 409 NOTE_READ_ONLY).
        call("PUT", "/api/notes/" + a, "{\"title\":\"새 제목\",\"body\":\"새 본문\",\"version\":7}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOTE_READ_ONLY"));
        call("PUT", "/api/notes/" + a + "/topic", "{\"topicId\":\"" + target + "\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOTE_READ_ONLY"));
        // 형식 오류 400은 지금처럼 먼저다.
        call("PUT", "/api/notes/" + a, "{\"title\":\"\",\"body\":\"x\",\"version\":0}").andExpect(status().isBadRequest());
        // 남의 노트는 읽기 전용 여부를 알리지 않고 404다.
        call("PUT", "/api/notes/" + a, "{\"title\":\"x\",\"body\":\"x\",\"version\":0}", otherBearer).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select body||'|'||version||'|'||(topic_id is null) from note where id=?", String.class, a)).isEqualTo("연결된 본문|0|true");
        call("DELETE", "/api/notes/" + b, null).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("select count(*) from note where id=?", Integer.class, b)).isZero();
        // 연결을 끊고 남긴 노트(link_id 없음)도 읽기 전용이고 linkId만 빠진다.
        jdbc.update("update note set link_id=null where id=?", a);
        JsonNode kept = json(call("GET", "/api/notes/" + a, null).andExpect(status().isOk()));
        assertThat(kept.has("linkId")).isFalse();
        assertThat(kept.path("source").asString()).isEqualTo("folder");
        assertThat(kept.path("readOnly").asBoolean()).isTrue();
        call("PUT", "/api/notes/" + a, "{\"title\":\"x\",\"body\":\"x\",\"version\":0}").andExpect(status().isConflict());
    }

    private UUID link(String name) throws Exception {
        return UUID.fromString(json(call("POST", "/api/note-links", mapper.writeValueAsString(Map.of("kind", "folder", "name", name)))
                .andExpect(status().isCreated())).path("id").asString());
    }

    @Test
    void 폴더가_한도보다_깊거나_보이지_않는_글자가_든_경로는_400이고_주제를_만들지_않는다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        // 한 글자 폴더를 잇댄 경로 하나가 주제를 수백 개 만들지 못하게 폴더 단계 수를 묶는다.
        // 보이지 않거나 표시를 바꾸는 글자는 JSON 이스케이프로 싣는다: C1 제어 문자, 줄·문단 구분자, 방향 덮어쓰기, 폭 없는 공백, 방향 격리, 짝 없는 서로게이트.
        List<String> bad = List.of("a/b/c/d/깊음.md", "a/".repeat(500) + "x.md",
                "c1\\u0085.md", "줄\\u2028구분.md", "문단\\u2029.md", "뒤집기\\u202Egpj.md", "폭없음\\u200B.md", "방향\\u2066.md", "짝없음\\ud800.md");
        for (String path : bad) {
            String request = body(List.of(file("정상.md", "a", "본문"), file("PATH", "b", "본문"))).replace("PATH", path);
            call("POST", files(link, sync), request).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("files[1].path"));
        }
        call("POST", files(link, sync), body(List.of(file("a/b/c/d/깊음.md", "b", "본문"))))
                .andExpect(jsonPath("$.error.details.fields[0].reason").value("too_deep"));
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isZero();

        // 한도 안의 깊이와 이모지 조합(ZWJ)·일부 문자에 쓰는 ZWNJ는 받는다.
        JsonNode ok = send(link, sync, List.of(file("a/b/c/세 단계.md", "c", "본문"), file("가족\u200D이모지.md", "d", "본문"),
                file("이음\u200C.md", "e", "본문")));
        assertThat(statuses(ok)).containsExactly("created", "created", "created");
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isEqualTo(3);
    }

    @Test
    void 한_요청이나_계정이_만들_수_있는_주제_수를_넘으면_413이고_반영하지_않는다() throws Exception {
        UUID link = link("학교 노트");
        UUID sync = start(link);
        // 새 주제 3개 + 2개 = 5개라 요청 한도(4개)를 넘는다. 먼저 만든 노트와 주제도 되돌린다.
        call("POST", files(link, sync), body(List.of(file("p/q/r/첫째.md", "a", "x"), file("s/t/둘째.md", "b", "y"))))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.error.code").value("UPLOAD_LIMIT_EXCEEDED"));
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isZero();

        // 나눠 보내면 된다. 이미 있는 주제를 쓰는 파일은 새 주제로 세지 않는다.
        assertThat(statuses(send(link, sync, List.of(file("p/q/r/첫째.md", "a", "x"), file("p/q/r/셋째.md", "c", "z"))))).containsExactly("created", "created");
        assertThat(statuses(send(link, sync, List.of(file("s/t/둘째.md", "b", "y"))))).containsExactly("created");
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isEqualTo(5);

        // 계정의 주제는 6개까지다. 하나는 더 만들 수 있고 그다음은 413이다.
        assertThat(statuses(send(link, sync, List.of(file("u/넷째.md", "d", "w"))))).containsExactly("created");
        call("POST", files(link, sync), body(List.of(file("p/q/r/다섯째.md", "e", "v"), file("w/여섯째.md", "f", "u"))))
                .andExpect(status().isPayloadTooLarge());
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isEqualTo(6);
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isEqualTo(4);
        // 한도에 닿아도 있는 주제에는 넣을 수 있다.
        assertThat(statuses(send(link, sync, List.of(file("p/q/r/다섯째.md", "e", "v"))))).containsExactly("created");
        // 직접 만드는 주제는 이 한도를 보지 않는다(기존 동작 그대로).
        topic("직접 만든 주제");
    }

    @Test
    void 연결을_끊고_남긴_노트도_계정의_연결된_노트_수에_들어_끊고_다시_연결해도_한도를_넘지_못한다() throws Exception {
        UUID first = link("처음 연결");
        UUID sync = start(first);
        List<Map<String, Object>> six = new ArrayList<>();
        for (int i = 0; i < 6; i++) six.add(file("a" + i + ".md", "a" + i, "본문 " + i));
        send(first, sync, six);
        send(first, sync, List.of(file("a6.md", "a6", "x"), file("a7.md", "a7", "x")));
        call("POST", finish(first, sync), null).andExpect(status().isOk());
        call("DELETE", "/api/note-links/" + first + "?notes=keep", null).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=? and source='folder' and link_id is null", Integer.class, userId)).isEqualTo(8);

        // 계정의 연결된 노트는 12개까지다. 끊고 남긴 8개를 세므로 새 연결에는 4개만 더 들어간다.
        UUID second = link("다시 연결");
        UUID again = start(second);
        List<Map<String, Object>> five = new ArrayList<>();
        for (int i = 0; i < 5; i++) five.add(file("b" + i + ".md", "b" + i, "본문 " + i));
        call("POST", files(second, again), body(five)).andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("UPLOAD_LIMIT_EXCEEDED"));
        assertThat(statuses(send(second, again, five.subList(0, 4)))).containsOnly("created");
        call("POST", files(second, again), body(List.of(file("b4.md", "b4", "x")))).andExpect(status().isPayloadTooLarge());
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=? and source='folder'", Integer.class, userId)).isEqualTo(12);
    }

    @Test
    void 연결_만들기는_플래그를_본_뒤_작은_한도까지만_본문을_읽는다() throws Exception {
        String huge = "{\"kind\":\"folder\",\"name\":\"" + "가".repeat(30_000) + "\"}";
        call("POST", "/api/note-links", huge).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.details.fields[0].field").value("body"))
                .andExpect(jsonPath("$.error.details.fields[0].reason").value("too_large"));
        assertThat(json(call("GET", "/api/note-links", null)).path("links")).isEmpty();
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='folder_link'");
        call("POST", "/api/note-links", huge).andExpect(status().isNotFound());
    }

    private UUID start(UUID link) throws Exception {
        JsonNode sync = json(call("POST", "/api/note-links/" + link + "/syncs", null).andExpect(status().isCreated()));
        assertThat(sync.path("linkId").asString()).isEqualTo(link.toString());
        assertThat(sync.path("limits").path("maxFilesPerRequest").asInt()).isEqualTo(6);
        assertThat(sync.path("limits").path("maxBodyChars").asInt()).isEqualTo(1_000_000);
        assertThat(sync.path("limits").path("maxAnalyzableChars").asInt()).isEqualTo(50_000);
        assertThat(sync.path("limits").path("maxFolderDepth").asInt()).isEqualTo(3);
        assertThat(sync.path("limits").path("maxNewTopicsPerRequest").asInt()).isEqualTo(4);
        assertThat(sync.path("limits").path("maxTopics").asInt()).isEqualTo(6);
        return UUID.fromString(sync.path("id").asString());
    }

    private JsonNode send(UUID link, UUID sync, List<Map<String, Object>> files) throws Exception {
        JsonNode result = json(call("POST", files(link, sync), body(files)).andExpect(status().isOk()));
        assertThat(result.path("results")).hasSize(files.size());
        return result;
    }

    private String body(List<Map<String, Object>> files) throws Exception { return mapper.writeValueAsString(Map.of("files", files)); }
    private static String files(UUID link, UUID sync) { return "/api/note-links/" + link + "/syncs/" + sync + "/files"; }
    private static String finish(UUID link, UUID sync) { return "/api/note-links/" + link + "/syncs/" + sync + "/finish"; }

    private static Map<String, Object> manifest(String path, String content) {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("path", path);
        file.put("modifiedAt", "2026-11-20T08:14:00Z");
        file.put("sha256", sha(content));
        return file;
    }

    private static Map<String, Object> file(String path, String content, String body) {
        Map<String, Object> file = manifest(path, content);
        file.put("body", body);
        return file;
    }

    /** 지어낸 해시. 서버는 다시 계산하지 않고 지난번 값과 같은지만 본다. */
    private static String sha(String content) {
        String hex = Integer.toHexString(content.hashCode() & 0x7fffffff);
        return "0".repeat(64 - hex.length()) + hex;
    }

    private UUID topicOf(UUID note) { return jdbc.queryForObject("select topic_id from note where id=?", UUID.class, note); }
    private static UUID noteId(JsonNode result, int index) { return UUID.fromString(result.path("results").get(index).path("noteId").asString()); }

    private static List<String> statuses(JsonNode result) {
        List<String> out = new ArrayList<>();
        result.path("results").forEach(item -> out.add(item.path("status").asString()));
        return out;
    }

    private static List<String> reasons(JsonNode result) {
        List<String> out = new ArrayList<>();
        result.path("results").forEach(item -> out.add(item.has("reason") ? item.path("reason").asString() : null));
        return out;
    }

    private static List<String> fields(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.propertyNames().forEach(out::add);
        return out;
    }
}
