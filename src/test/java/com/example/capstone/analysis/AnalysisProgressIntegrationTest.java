package com.example.capstone.analysis;

import java.time.Instant;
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

/** GET /analysis/progress(연결한 노트 제안): 노트 단위 집계, 플래그별 응답, 다른 사용자의 노트가 섞이지 않음. */
@SpringBootTest(properties = {"capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalysisProgressIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @BeforeEach
    void flagsOff() {
        setFlags(false, false, "developers");
    }

    @Test
    void 두_플래그가_모두_꺼진_계정은_404다() throws Exception {
        call("GET", "/api/analysis/progress", null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        call("GET", "/api/analysis/progress", null, "invalid").andExpect(status().isUnauthorized());
    }

    @Test
    void 둘_중_하나만_켜져도_200이고_캐시하지_않는다() throws Exception {
        note("하나", null, "본문");
        for (String key : new String[] {"connections_home", "folder_link"}) {
            jdbc.update("update feature_flag set enabled=(key=?), audience='all' where key in ('connections_home','folder_link')", key);
            call("GET", "/api/analysis/progress", null).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.noteCount").value(1));
        }
    }

    @Test
    void 개발자_계정만_단계에서는_다른_계정이_404다() throws Exception {
        setFlags(true, false, "developers");
        String developer = tokens.issue(users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now())).getId());
        call("GET", "/api/analysis/progress", null).andExpect(status().isNotFound());
        call("GET", "/api/analysis/progress", null, developer).andExpect(status().isOk()).andExpect(jsonPath("$.noteCount").value(0));
    }

    @Test
    void 노트_하나는_먼저_걸린_한_곳에만_센다() throws Exception {
        setFlags(true, false, "all");
        UUID analyzed = note("분석됨", null, "본문 하나");
        UUID analyzedAgain = note("다시 도는 중", null, "본문 둘");
        UUID running = note("도는 중", null, "본문 셋");
        UUID waiting = note("일괄 대기", null, "본문 넷");
        UUID failed = note("실패", null, "본문 다섯");
        UUID cancelled = note("취소", null, "본문 여섯");
        UUID edited = note("고친 뒤", null, "본문 일곱");
        UUID superseded = note("대체됨", null, "본문 여덟");
        note("요청 전", null, "본문 아홉");
        note("빈 본문", null, "");
        note("공백 본문", null, " \n\t  ");
        note("너무 긴 본문", null, "가".repeat(50001));
        note("딱 한도", null, "가".repeat(50000));
        UUID retried = note("실패 뒤 성공", null, "본문 열둘");

        job(analyzed, 0, "succeeded", "succeeded", "single");
        job(analyzedAgain, 0, "succeeded", "succeeded", "single");
        job(analyzedAgain, 0, "pending", "queued", "single");
        job(running, 0, "running", "running", "single");
        job(waiting, 0, "pending", "queued", "batch");
        job(failed, 0, "failed", "failed", "single");
        job(cancelled, 0, "failed", "cancelled", "single");
        job(edited, 0, "succeeded", "succeeded", "single");
        call("PUT", "/api/notes/" + edited, "{\"title\":\"고친 뒤\",\"body\":\"고친 본문\",\"version\":0}").andExpect(status().isOk());
        job(superseded, 0, "failed", "superseded", "single");
        job(retried, 0, "failed", "failed", "single");
        job(retried, 0, "succeeded", "succeeded", "single");

        otherNotes();
        JsonNode progress = json(call("GET", "/api/analysis/progress", null).andExpect(status().isOk()));
        assertThat(counts(progress)).containsExactly(14, 3, 1, 1, 2, 3);
        // 다른 사용자의 노트와 작업은 읽지 않고, 그쪽도 자기 노트만 센다.
        JsonNode theirs = json(call("GET", "/api/analysis/progress", null, otherBearer).andExpect(status().isOk()));
        assertThat(counts(theirs)).containsExactly(2, 1, 0, 0, 1, 0);
    }

    @Test
    void 조회는_작업을_만들거나_바꾸지_않는다() throws Exception {
        setFlags(true, true, "all");
        UUID queued = note("대기", null, "본문");
        job(queued, 0, "pending", "queued", "single");
        int jobs = jdbc.queryForObject("select count(*) from analysis_job", Integer.class);
        String state = jdbc.queryForObject("select string_agg(status||lifecycle_state, ',') from analysis_job", String.class);
        call("GET", "/api/analysis/progress", null).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from analysis_job", Integer.class)).isEqualTo(jobs);
        assertThat(jdbc.queryForObject("select string_agg(status||lifecycle_state, ',') from analysis_job", String.class)).isEqualTo(state);
    }

    /** 순서: noteCount, analyzed, running, waiting, failed, excluded */
    private static java.util.List<Integer> counts(JsonNode node) {
        return java.util.List.of(node.path("noteCount").asInt(), node.path("analyzedCount").asInt(), node.path("runningCount").asInt(),
                node.path("waitingCount").asInt(), node.path("failedCount").asInt(), node.path("excludedCount").asInt());
    }

    private void otherNotes() throws Exception {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("title", "남의 분석됨");
        fields.put("topicId", null);
        fields.put("body", "남의 본문");
        UUID analyzed = UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(fields), otherBearer).andExpect(status().isCreated())).path("id").asString());
        fields.put("title", "남의 실패");
        UUID failed = UUID.fromString(json(call("POST", "/api/notes", mapper.writeValueAsString(fields), otherBearer).andExpect(status().isCreated())).path("id").asString());
        jobFor(otherId, analyzed, 0, "succeeded", "succeeded", "single");
        jobFor(otherId, failed, 0, "failed", "failed", "single");
    }

    private void job(UUID note, int version, String status, String lifecycle, String queueClass) {
        jobFor(userId, note, version, status, lifecycle, queueClass);
    }

    private void jobFor(UUID user, UUID note, int version, String status, String lifecycle, String queueClass) {
        jdbc.update("insert into analysis_job(id,note_id,note_version,status,extractor,user_id,lifecycle_state,queue_class,created_at) values(?,?,?,?,'fixture',?,?,?,clock_timestamp())",
                UUID.randomUUID(), note, version, status, user, lifecycle, queueClass);
    }

    private void setFlags(boolean home, boolean folder, String audience) {
        jdbc.update("update feature_flag set enabled=?, audience=? where key='connections_home'", home, audience);
        jdbc.update("update feature_flag set enabled=?, audience=? where key='folder_link'", folder, audience);
    }
}
