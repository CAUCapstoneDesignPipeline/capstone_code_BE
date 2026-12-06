package com.example.capstone.note;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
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

/** POST·DELETE /example-notes(연결한 노트 제안): 플래그, 복사, 한 번에 지우기, 다른 사용자의 노트가 섞이지 않음. */
@SpringBootTest(properties = {"capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ExampleNoteIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @BeforeEach
    void flags() {
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='connections_home'");
    }

    @Test
    void 꺼진_계정은_넣기가_404이고_아무것도_만들지_않는다() throws Exception {
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='connections_home'");
        call("POST", "/api/example-notes", null).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        assertThat(count(userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isZero();
        // folder_link만 켜져 있어도 예시 노트는 connections_home 소관이다.
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='folder_link'");
        call("POST", "/api/example-notes", null).andExpect(status().isNotFound());
        call("POST", "/api/example-notes", null, "invalid").andExpect(status().isUnauthorized());
        call("DELETE", "/api/example-notes", null, "invalid").andExpect(status().isUnauthorized());
    }

    @Test
    void 개발자_계정만_단계에서는_다른_계정이_404다() throws Exception {
        jdbc.update("update feature_flag set enabled=true, audience='developers' where key='connections_home'");
        String developer = tokens.issue(users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now())).getId());
        call("POST", "/api/example-notes", null).andExpect(status().isNotFound());
        call("POST", "/api/example-notes", null, developer).andExpect(status().isCreated());
    }

    @Test
    void 묶음을_과목별_최상위_주제에_복사하고_다시_보내면_더_넣지_않는다() throws Exception {
        UUID mine = note("내 노트", null, "직접 쓴 노트");
        JsonNode installed = json(call("POST", "/api/example-notes", null).andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store")));
        assertThat(installed.path("noteCount").asInt()).isEqualTo(12);
        assertThat(count(userId)).isEqualTo(12);

        JsonNode topics = json(call("GET", "/api/topics", null).andExpect(status().isOk())).path("topics");
        assertThat(topics.size()).isEqualTo(3);
        for (JsonNode topic : topics) {
            assertThat(topic.path("parentId").isNull()).isTrue();
            assertThat(topic.path("noteCount").asInt()).isBetween(3, 4);
            assertThat(topic.has("exampleSet")).isFalse();
        }
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=? and example_set is not null", Integer.class, userId)).isEqualTo(3);
        // 넣기는 분석 작업을 만들지 않는다.
        assertThat(jdbc.queryForObject("select count(*) from analysis_job where user_id=?", Integer.class, userId)).isZero();

        JsonNode list = json(call("GET", "/api/notes", null).andExpect(status().isOk())).path("notes");
        assertThat(list.size()).isEqualTo(13);
        for (JsonNode summary : list) {
            if (summary.path("id").asString().equals(mine.toString())) {
                assertThat(summary.has("example")).isFalse();
            } else {
                assertThat(summary.path("example").asBoolean()).isTrue();
            }
        }
        JsonNode single = json(call("GET", "/api/notes/" + mine, null));
        assertThat(single.has("example")).isFalse();
        assertThat(single.has("topicId")).isTrue();

        JsonNode again = json(call("POST", "/api/example-notes", null).andExpect(status().isOk()));
        assertThat(again.path("noteCount").asInt()).isEqualTo(12);
        assertThat(count(userId)).isEqualTo(12);
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isEqualTo(3);
    }

    @Test
    void 예시_노트는_직접_쓴_노트처럼_고치고_옮길_수_있고_표시는_남는다() throws Exception {
        call("POST", "/api/example-notes", null).andExpect(status().isCreated());
        UUID example = firstExample(userId);
        JsonNode before = json(call("GET", "/api/notes/" + example, null));
        JsonNode edited = json(call("PUT", "/api/notes/" + example,
                "{\"title\":\"" + before.path("title").asString() + "\",\"body\":\"내가 고친 본문\",\"version\":" + before.path("version").asInt() + "}")
                .andExpect(status().isOk()));
        assertThat(edited.path("example").asBoolean()).isTrue();
        JsonNode moved = json(call("PUT", "/api/notes/" + example + "/topic", "{\"topicId\":null}").andExpect(status().isOk()));
        assertThat(moved.path("example").asBoolean()).isTrue();
    }

    @Test
    void 같은_이름의_최상위_주제와_같은_제목의_노트는_덮어쓰지_않는다() throws Exception {
        UUID os = topic("운영체제");
        UUID own = note("프로세스와 스레드", os, "내가 쓴 프로세스 노트");
        JsonNode installed = json(call("POST", "/api/example-notes", null).andExpect(status().isCreated()));
        assertThat(installed.path("noteCount").asInt()).isEqualTo(11);
        assertThat(jdbc.queryForObject("select body from note where id=?", String.class, own)).isEqualTo("내가 쓴 프로세스 노트");
        assertThat(jdbc.queryForObject("select example_set is null from note where id=?", Boolean.class, own)).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=? and name='운영체제'", Integer.class, userId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select example_set is null from topic where id=?", Boolean.class, os)).isTrue();

        call("DELETE", "/api/example-notes", null).andExpect(status().isNoContent());
        assertThat(count(userId)).isZero();
        // 내 주제와 내 노트는 남는다. 넣기가 만든 다른 주제는 비어서 함께 지워진다.
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from note where id=?", Integer.class, own)).isEqualTo(1);
    }

    @Test
    void 지우기는_고친_노트까지_모두_지우고_빈_예시_주제만_지운다() throws Exception {
        UUID mine = note("내 노트", null, "직접 쓴 노트");
        call("POST", "/api/example-notes", null).andExpect(status().isCreated());
        UUID example = firstExample(userId);
        JsonNode before = json(call("GET", "/api/notes/" + example, null));
        call("PUT", "/api/notes/" + example, "{\"title\":\"고친 제목\",\"body\":\"고친 본문\",\"version\":" + before.path("version").asInt() + "}").andExpect(status().isOk());
        // 한 예시 주제에 사용자가 자기 노트를 넣어 둔다. 그 주제는 지운 뒤에도 남아야 한다.
        UUID keptTopic = jdbc.queryForObject("select id from topic where user_id=? and example_set is not null order by sort_order limit 1", UUID.class, userId);
        UUID placed = note("내가 넣은 노트", keptTopic, "예시 주제 안의 내 노트");

        call("DELETE", "/api/example-notes", null).andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(count(userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from note where id in (?,?)", Integer.class, mine, placed)).isEqualTo(2);
        assertThat(jdbc.queryForList("select id from topic where user_id=?", UUID.class, userId)).containsExactly(keptTopic);
        assertThat(jdbc.queryForObject("select sort_order from topic where id=?", Integer.class, keptTopic)).isZero();

        // 없어도 204이고 아무것도 바뀌지 않는다.
        call("DELETE", "/api/example-notes", null).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isEqualTo(2);
        // 지운 뒤에는 다시 넣을 수 있다.
        call("POST", "/api/example-notes", null).andExpect(status().isCreated());
    }

    @Test
    void 묶음의_모든_노트가_제목_충돌로_건너뛰어지면_넣은_것이_없어_200과_0을_준다() throws Exception {
        var bundle = new com.example.capstone.note.service.ExampleNoteCatalog(mapper).bundle();
        for (var subject : bundle.subjects()) {
            UUID own = topic(subject.name());
            for (var entry : subject.notes()) { note(entry.title(), own, "내가 쓴 " + entry.title()); }
        }
        int topics = jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId);
        for (int i = 0; i < 2; i++) {
            JsonNode installed = json(call("POST", "/api/example-notes", null).andExpect(status().isOk()));
            assertThat(installed.path("noteCount").asInt()).isZero();
        }
        assertThat(count(userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from note where user_id=?", Integer.class, userId)).isEqualTo(bundle.noteCount());
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isEqualTo(topics);
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=? and example_set is not null", Integer.class, userId)).isZero();
    }

    @Test
    void 분석_근거가_붙은_예시_노트도_지우고_다른_사용자의_자료는_그대로다() throws Exception {
        call("POST", "/api/example-notes", null).andExpect(status().isCreated());
        call("POST", "/api/example-notes", null, otherBearer).andExpect(status().isCreated());
        UUID analyzed = firstExample(userId);
        jdbc.update("insert into evidence_span (user_id,note_id,note_version,start_offset,end_offset,quote) values (?,?,0,0,5,'quote')", userId, analyzed);
        call("DELETE", "/api/example-notes", null).andExpect(status().isNoContent());
        assertThat(count(userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isZero();
        assertThat(jdbc.queryForObject("select status from evidence_span where user_id=?", String.class, userId)).isEqualTo("lost");
        // 다른 사용자의 자료는 이 요청에 닿지 않는다.
        assertThat(count(otherId)).isEqualTo(12);
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, otherId)).isEqualTo(3);
    }

    @Test
    void 플래그를_끈_뒤에도_지울_수_있다() throws Exception {
        call("POST", "/api/example-notes", null).andExpect(status().isCreated());
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key in ('connections_home','folder_link')");
        call("DELETE", "/api/example-notes", null).andExpect(status().isNoContent());
        assertThat(count(userId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, userId)).isZero();
    }

    @Test
    void 다른_사용자의_예시_노트와_노트는_섞이지_않는다() throws Exception {
        call("POST", "/api/example-notes", null, otherBearer).andExpect(status().isCreated());
        UUID theirOwn = UUID.fromString(json(call("POST", "/api/notes", "{\"title\":\"남의 노트\",\"topicId\":null,\"body\":\"남의 본문\"}", otherBearer)
                .andExpect(status().isCreated())).path("id").asString());
        // 내가 아직 안 넣었으면 남이 넣어 둔 것 때문에 200이 되면 안 된다.
        assertThat(json(call("POST", "/api/example-notes", null).andExpect(status().isCreated())).path("noteCount").asInt()).isEqualTo(12);
        assertThat(count(otherId)).isEqualTo(12);

        call("DELETE", "/api/example-notes", null).andExpect(status().isNoContent());
        assertThat(count(userId)).isZero();
        assertThat(count(otherId)).isEqualTo(12);
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=?", Integer.class, otherId)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from note where id=?", Integer.class, theirOwn)).isEqualTo(1);
        // 남의 예시 노트 id로는 아무것도 지울 수 없다. 요청에 사용자 id를 받지 않는다.
        UUID theirs = firstExample(otherId);
        call("DELETE", "/api/notes/" + theirs, null).andExpect(status().isNotFound());
        assertThat(count(otherId)).isEqualTo(12);
    }

    @Test
    void 묶음은_과목_둘_이상이고_제목이_겹치지_않는다() {
        var catalog = new com.example.capstone.note.service.ExampleNoteCatalog(mapper);
        var bundle = catalog.bundle();
        assertThat(bundle.subjects().size()).isBetween(2, 4);
        var titles = new HashSet<String>();
        for (var subject : bundle.subjects()) {
            assertThat(subject.notes().size()).isBetween(3, 4);
            for (var entry : subject.notes()) {
                assertThat(entry.title()).isNotBlank().doesNotContain("/");
                assertThat(entry.body().length()).isBetween(200, 3000);
                assertThat(titles.add(subject.name() + "/" + entry.title())).isTrue();
            }
        }
        assertThat(bundle.noteCount()).isEqualTo(12);
        assertThat(List.copyOf(titles)).doesNotContainNull();
    }

    private int count(UUID user) {
        return jdbc.queryForObject("select count(*) from note where user_id=? and example_set is not null", Integer.class, user);
    }

    private UUID firstExample(UUID user) {
        return jdbc.queryForObject("select id from note where user_id=? and example_set is not null order by title limit 1", UUID.class, user);
    }
}
