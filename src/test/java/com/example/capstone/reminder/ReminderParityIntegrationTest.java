package com.example.capstone.reminder;

import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.service.ReminderService;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 전에 배운 내용 알림의 기준 일치(#210). 실험(AI experiments/reminder/criteria.py)이 지어낸 노트 42개로 낸 결과(expected.json)를
 * 조회 API가 같은 순서로 내는지 본다. 고정 입력(topics.json, notes.json, config.json, expected.json)은 실험 저장소의 것과 같고, 여기서 고치지 않는다.
 * 주제(수강 학기 포함)·노트·그만 보기는 API로 만들고, 분석 결과(작업·snapshot·개념 항목)는 분석 작업이 쓰는 표에 직접 넣는다.
 * notes.json의 when은 그 노트의 최상위 주제의 학기 순번이고, 서버가 주제의 학기로 같은 값을 채우는지도 본다.
 */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class ReminderParityIntegrationTest extends ReminderParitySupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired
    ReminderService reminders;

    @Test
    void 서버의_기준_설정은_실험의_설정과_값이_같다() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/reminder/criteria.json")) {
            assertEquals(fixture("config.json"), mapper.readTree(in));
        }
    }

    @Test
    void 조회_결과는_실험의_기대값과_순서까지_같다() throws Exception {
        List<UUID> notes = seed();
        // 노트를 만든 시각은 API가 정한 그대로다(모두 몇 초 안). 시점은 작성 시각이 아니라 주제의 학기로 정한다
        assertWhen();
        assertEquals(51, assertCases("expected.json", this::api));
        assertEquals(42, notes.size());
    }

    @Test
    void 노트_작성_시각을_뒤섞어도_결과가_같다() throws Exception {
        List<UUID> notes = seed();
        // 학기가 늦은 과목의 노트일수록 먼저 쓴 것으로 하고, 같은 학기 안에서도 순서를 섞는다. 작성 시각으로 가리면 많은 표시가 빠진다
        List<UUID> shuffled = new ArrayList<>(notes);
        Collections.shuffle(shuffled, new Random(210));
        List<JsonNode> fixtures = new ArrayList<>();
        fixture("notes.json").forEach(fixtures::add);
        Map<UUID, Long> term = new HashMap<>();
        for (JsonNode n : fixtures) {
            term.put(UUID.fromString(n.path("id").asString()), n.path("when").isNull() ? null : n.path("when").asLong());
        }
        shuffled.sort(Comparator.comparing((UUID id) -> term.get(id), Comparator.nullsFirst(Comparator.<Long>reverseOrder())));
        long at = 1_700_000_000L;
        for (UUID id : shuffled) {
            jdbc.update("update note set created_at=? where id=?", Timestamp.from(Instant.ofEpochSecond(at)), id);
            at += 30L * 86_400;
        }
        assertWhen();
        assertEquals(51, assertCases("expected.json", this::api));
    }

    /** 서버가 세는 데 쓰는 노트의 시점이 고정 입력의 when(최상위 주제의 학기 순번, 없으면 null)과 같다. */
    private void assertWhen() throws Exception {
        Map<String, Long> server = new HashMap<>();
        for (ReminderCriteria.Keys keys : reminders.summaries(userId)) {
            server.put(keys.id(), keys.when());
        }
        JsonNode notes = fixture("notes.json");
        assertEquals(notes.size(), server.size());
        for (JsonNode n : notes) {
            String id = n.path("id").asString();
            assertTrue(server.containsKey(id), id);
            assertEquals(n.path("when").isNull() ? null : n.path("when").asLong(), server.get(id), id);
        }
    }
}
