package com.example.capstone.reminder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.reminder.repository.ReminderSenseDecisionRepository;
import com.example.capstone.reminder.repository.ReminderSenseRunRepository;
import com.example.capstone.reminder.worker.ReminderSenseWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 판정 사용 설정(sense.decision.enabled)이 운영 기준 파일 그대로 꺼져 있을 때(#243, docs #77): 분석 완료 트랜잭션은 설정만 보고 끝나
 * reminder 플래그를 읽지 않고 대기 행을 쓰지 않으며, 판정 worker는 DB를 보지 않고, AI로 나가는 판정 요청이 0건이다. 분석 작업의 결과(AI에 보낸 요청의 경로와
 * 저장한 개념 항목)는 reminder 플래그와 무관하게 같다. 판정 경로가 대기 행·실패 대신 그대로 남아 있는 것을 보려고 가짜 판정 경로를 붙여 둔다.
 */
@SpringBootTest(properties = {"capstone.ai.enabled=true", "capstone.ai.pipeline.synthetic-stub=true", "capstone.ai.execution.budget-microunits=1000",
        "capstone.ai.execution.currency=KRW", "capstone.ai.execution.worker-enabled=false", "capstone.ai.execution.readiness-cache=0s",
        "capstone.ai.client.retry-base=0s"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ReminderSenseOffIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server = new SyntheticPipelineServer();
    static final FakeReminderSense sense = new FakeReminderSense();
    static final Path policy = policy();

    static Path policy() {
        try {
            Path path = Files.createTempFile("synthetic-policy-", ".json");
            Files.writeString(path, SyntheticPipelineServer.POLICY);
            return path;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url", () -> server.uri().toString());
        p.add("capstone.ai.client.service-token", () -> SyntheticPipelineServer.TOKEN);
        p.add("capstone.ai.pipeline.policy-file", policy::toString);
    }

    @AfterAll
    static void cleanup() throws Exception {
        server.close();
        Files.delete(policy);
    }

    @Autowired AnalysisWorker worker;
    @Autowired ReminderSenseWorker senseWorker;
    @MockitoSpyBean FeatureFlagService features;
    @MockitoSpyBean ReminderSenseRunRepository runs;
    @MockitoSpyBean ReminderSenseDecisionRepository decisions;

    @BeforeEach
    void reset() {
        server.requests.clear();
        server.paths.clear();
        server.keywords = ReminderSenseFlowIntegrationTest.KEYWORDS;
        server.handlers.put(FakeReminderSense.PATH, sense);
        sense.reset();
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='reminder'");
    }

    @Test
    void 설정이_꺼져_있으면_완료는_플래그를_읽지_않고_대기_행도_요청도_없다() throws Exception {
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, ReminderSenseFlowIntegrationTest.OLD);
        UUID now = note("트랜잭션과 잠금", db, ReminderSenseFlowIntegrationTest.NOW_LINE + "\n");
        Mockito.clearInvocations(features, runs, decisions);
        analyze(old);
        analyze(now);
        Mockito.verify(features, Mockito.never()).reminderEnabled(Mockito.any());
        Mockito.verifyNoInteractions(runs, decisions);
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_run", Integer.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_decision", Integer.class));

        // worker는 DB를 보지 않는다: 남아 있는 대기 행과 표시가 끊긴 실행 중 행도 집지 않고 닫지 않는다
        jdbc.update("insert into reminder_sense_run(user_id,note_id,job_id,status) values(?,?,gen_random_uuid(),'queued')", userId, now);
        jdbc.update("""
                insert into reminder_sense_run(user_id,note_id,job_id,status,lease_token,lease_until,started_at)
                values(?,?,gen_random_uuid(),'running',gen_random_uuid(),clock_timestamp()-interval '1 minute',clock_timestamp()-interval '2 minutes')
                """, userId, old);
        assertFalse(senseWorker.runOne());
        senseWorker.tick();
        Mockito.verifyNoInteractions(runs, decisions);
        assertEquals(List.of("queued", "running"), jdbc.queryForList("select status from reminder_sense_run order by status", String.class));
        assertEquals(0, sense.received.size());
        assertFalse(server.paths.contains(FakeReminderSense.PATH));
        jdbc.update("delete from reminder_sense_run");
    }

    @Test
    void 분석의_요청과_결과는_reminder_플래그와_무관하게_같다() throws Exception {
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, ReminderSenseFlowIntegrationTest.OLD);
        UUID now = note("트랜잭션과 잠금", db, ReminderSenseFlowIntegrationTest.NOW_LINE + "\n");
        analyze(old);
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='reminder'");
        server.paths.clear();
        UUID off = analyze(now);
        List<String> offPaths = List.copyOf(server.paths);
        List<String> offItems = items(off);
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='reminder'");
        server.paths.clear();
        UUID on = analyze(now);
        assertEquals(offPaths, server.paths);
        assertEquals(offItems, items(on));
        assertFalse(offPaths.isEmpty());
        assertEquals(0, sense.received.size());
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_run", Integer.class));
    }

    /** 같은 확인이 기준 일치 쪽에도 있다(ReminderSenseParityIntegrationTest의 설정을 끈 조회 경우). 여기서는 판정 행이 있을 때의 응답을 직접 본다. */
    @Test
    void 설정이_꺼진_조회는_판정을_읽지_않고_표에_판정이_있어도_무시한다() throws Exception {
        UUID os = topic("운영체제"), db = topic("데이터베이스");
        UUID old = note("동기화", os, ReminderSenseFlowIntegrationTest.OLD);
        UUID now = note("트랜잭션과 잠금", db, ReminderSenseFlowIntegrationTest.NOW_LINE + "\n");
        analyze(old);
        analyze(now);
        String before = call("GET", "/api/notes/" + now + "/reminders", null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        // 6번 기준에 떨어지는 쌍을 통과시키는 판정을 표에 넣어도(켜져 있으면 표시가 생긴다) 꺼진 조회는 그대로다
        jdbc.update("""
                insert into reminder_sense_decision(user_id,note_id,keyword_key,source_note_id,sentence_sha256,prompt_version,model,sense,explains)
                values(?,?,'교착 상태',?,?,'reminder-sense-1','reminder-sense-model',1,1)
                """, userId, now, old, com.example.capstone.reminder.domain.ReminderSense.hash(ReminderSenseFlowIntegrationTest.NOW_LINE, ReminderSenseFlowIntegrationTest.DEADLOCK));
        Mockito.clearInvocations(decisions);
        String after = call("GET", "/api/notes/" + now + "/reminders", null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertEquals(before, after);
        assertTrue(json(call("GET", "/api/notes/" + now + "/reminders", null)).path("items").isEmpty());
        Mockito.verifyNoInteractions(decisions);
        jdbc.update("delete from reminder_sense_decision");
    }

    private List<String> items(UUID job) {
        return jdbc.queryForList("select kind||':'||coalesce(external_ref,'')||':'||coalesce(value->>'label','') from analysis_graph_item where job_id=? order by 1", String.class, job);
    }

    private UUID analyze(UUID note) throws Exception {
        UUID job = UUID.fromString(json(call("POST", "/api/notes/" + note + "/analysis", null).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(worker.runOne());
        assertEquals("succeeded", jdbc.queryForObject("select status from analysis_job where id=?", String.class, job));
        return job;
    }
}
