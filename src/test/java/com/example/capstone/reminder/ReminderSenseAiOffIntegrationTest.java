package com.example.capstone.reminder;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.reminder.client.ReminderSenseClient;
import com.example.capstone.reminder.worker.ReminderSenseWorker;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 판정 사용 설정은 켜져 있지만 AI 사용(capstone.ai.enabled)이 꺼져 있을 때(#243, docs #77): 판정 전용 client는 주소와 토큰이 있어도 갖춰지지 않은 것으로 보고,
 * 남아 있던 대기 행은 AI를 부르지 않고 skipped·UNAVAILABLE로 닫는다. 판정 경로를 붙인 가짜 서버는 요청을 하나도 받지 않는다.
 */
@SpringBootTest(properties = {"capstone.ai.enabled=false", "capstone.ai.execution.worker-enabled=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(SenseDecisionOn.class)
class ReminderSenseAiOffIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server = new SyntheticPipelineServer();
    static final FakeReminderSense sense = new FakeReminderSense();

    @DynamicPropertySource
    static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url", () -> server.uri().toString());
        p.add("capstone.ai.client.service-token", () -> SyntheticPipelineServer.TOKEN);
    }

    @AfterAll
    static void cleanup() {
        server.close();
    }

    @Autowired ReminderSenseWorker senseWorker;
    @Autowired ReminderSenseClient client;

    @Test
    void AI_사용이_꺼져_있으면_요청을_보내지_않고_UNAVAILABLE로_건너뛴다() throws Exception {
        server.handlers.put(FakeReminderSense.PATH, sense);
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='reminder'");
        assertFalse(client.configured());
        assertFalse(client.permitted());
        UUID now = note("트랜잭션과 잠금", topic("데이터베이스"), ReminderSenseFlowIntegrationTest.NOW_LINE + "\n");
        jdbc.update("insert into reminder_sense_run(user_id,note_id,job_id,status) values(?,?,gen_random_uuid(),'queued')", userId, now);
        assertTrue(senseWorker.runOne());
        assertEquals(List.of("skipped", "UNAVAILABLE", "0", "0"), jdbc.queryForList(
                "select status,reason,cast(pairs as text) p,cast(decided as text) d from reminder_sense_run where note_id=?", now).stream()
                .flatMap(r -> java.util.stream.Stream.of((String) r.get("status"), (String) r.get("reason"), (String) r.get("p"), (String) r.get("d"))).toList());
        assertNotNull(jdbc.queryForObject("select finished_at from reminder_sense_run where note_id=?", java.sql.Timestamp.class, now));
        assertEquals(0, sense.received.size());
        assertTrue(server.paths.isEmpty());
        assertFalse(senseWorker.runOne());
    }
}
