package com.example.capstone.note;

import java.util.ArrayList;
import java.util.List;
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
import com.example.capstone.support.ApiIntegrationSupport;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 연결한 노트의 저장 열(#213)을 더해도 직접 쓴 노트·주제의 응답 모양이 이전과 같은지 본다.
 * 새 열은 기본값으로 저장되고 응답에는 나오지 않으며, 연결한 노트의 두 플래그를 모두에게 켜도 같다.
 */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class NoteSourceLegacyResponseIntegrationTest extends ApiIntegrationSupport {
    private static final List<String> NOTE_FIELDS = List.of("id", "topicId", "title", "body", "version", "createdAt", "updatedAt");
    private static final List<String> SUMMARY_FIELDS = List.of("id", "topicId", "title", "snippet", "version", "updatedAt");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Test
    void 직접_쓴_노트는_새_열이_기본값이고_응답은_이전_필드만_있다() throws Exception {
        for (String flags : new String[] {"false", "true"}) {
            jdbc.update("update feature_flag set enabled=" + flags + ", audience='all' where key in ('connections_home','folder_link')");
            UUID topic = topic("운영체제 " + flags);
            UUID filed = note("스케줄링 " + flags, topic, "프로세스 스케줄링 본문");
            UUID loose = note("미분류 " + flags, null, "본문");

            assertThat(jdbc.queryForList("select source||':'||(link_id is null)||':'||(external_path is null)||':'||external_missing||':'||(example_set is null) "
                    + "from note where id in (?,?)", String.class, filed, loose)).containsOnly("manual:true:true:false:true");

            JsonNode created = json(call("GET", "/api/notes/" + loose, null).andExpect(status().isOk()));
            assertThat(fields(created)).isEqualTo(NOTE_FIELDS);
            assertThat(created.path("topicId").isNull()).isTrue();
            JsonNode edited = json(call("PUT", "/api/notes/" + filed,
                    "{\"title\":\"스케줄링 고침 " + flags + "\",\"body\":\"새 본문\",\"version\":0}").andExpect(status().isOk()));
            assertThat(fields(edited)).isEqualTo(NOTE_FIELDS);
            JsonNode moved = json(call("PUT", "/api/notes/" + filed + "/topic", "{\"topicId\":null}").andExpect(status().isOk()));
            assertThat(fields(moved)).isEqualTo(NOTE_FIELDS);
            assertThat(moved.path("topicId").isNull()).isTrue();

            JsonNode list = json(call("GET", "/api/notes", null).andExpect(status().isOk()));
            assertThat(list.path("notes").size()).isPositive();
            for (JsonNode summary : list.path("notes")) {
                assertThat(fields(summary)).isEqualTo(SUMMARY_FIELDS);
            }
            assertThat(jdbc.queryForObject("select count(*) from analysis_job where queue_class<>'single'", Integer.class)).isZero();
        }
    }

    @Test
    void 예시_표시가_있는_주제도_응답에_새_필드가_없다() throws Exception {
        UUID topic = topic("자료구조");
        String before = call("GET", "/api/topics", null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        jdbc.update("update topic set example_set='cs-basics' where id=?", topic);
        String after = call("GET", "/api/topics", null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(after).isEqualTo(before);
    }

    private static List<String> fields(JsonNode node) {
        var out = new ArrayList<String>();
        node.propertyNames().forEach(out::add);
        return out;
    }
}
