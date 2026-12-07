package com.example.capstone.reminder;

import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.note.service.NoteService;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;
import com.example.capstone.reminder.domain.ReminderSense;
import com.example.capstone.reminder.repository.ReminderDismissalRepository;
import com.example.capstone.reminder.repository.ReminderEventRepository;
import com.example.capstone.reminder.repository.ReminderSenseDecisionRepository;
import com.example.capstone.reminder.repository.ReminderSourceRepository;
import com.example.capstone.reminder.service.ReminderService;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 저장된 판정을 쓴 조회의 기준 일치(#243, docs #77). 실험(AI experiments/reminder/criteria.py)의 marks(..., decisions=)가 지어낸 노트 42개와 판정 51개(18가지 경우)로
 * 낸 결과(expected-decisions.json)를 판정 사용 설정을 켠 서버의 조회 API가 같은 순서로 내는지 본다. 판정은 고정 입력(decisions.json)의 두 문장을 계약의 맞추기 규칙으로
 * 해시해 reminder_sense_decision에 넣는다(두 확률 가운데 하나가 없는 판정은 표에 넣을 수 없으니 넣지 않는다). 노트 id는 고정 입력의 것과 같다.
 * 같은 판정이 표에 있어도 설정을 끈 조회는 판정을 읽지 않고 기존 기대값(expected.json)과 같은 결과를 낸다.
 */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(SenseDecisionOn.class)
class ReminderSenseParityIntegrationTest extends ReminderParitySupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Autowired FeatureFlagService features;
    @Autowired NoteService noteService;
    @Autowired ReminderDismissalRepository dismissals;
    @Autowired ReminderEventRepository events;
    @Autowired ReminderSourceRepository sources;
    @Autowired ReminderCriteria criteria;
    @MockitoSpyBean ReminderSenseDecisionRepository decisions;

    /** 고정 입력의 판정 가운데 두 확률이 모두 있는 것을 표에 넣는다. 넣은 행 수를 준다. */
    private int insertDecisions() throws Exception {
        int rows = 0;
        for (JsonNode p : fixture("decisions.json").path("pairs")) {
            if (p.path("sense").isNull() || p.path("explains").isNull()) {
                continue;   // 한 질문만 답이 있는 쌍은 행이 없다(두 확률은 NOT NULL)
            }
            String hash = ReminderSense.hash(p.path("currentSentence").asString(), p.path("sourceSentence").asString());
            rows += jdbc.update("""
                    insert into reminder_sense_decision(user_id,note_id,keyword_key,source_note_id,sentence_sha256,prompt_version,model,sense,explains)
                    values(?,?,?,?,?,?,'fixture',?,?)
                    """, userId, UUID.fromString(p.path("noteId").asString()), p.path("key").asString(), UUID.fromString(p.path("sourceNoteId").asString()), hash,
                    p.path("promptVersion").asString(), p.path("sense").asDouble(), p.path("explains").asDouble());
        }
        return rows;
    }

    @Test
    void 켜진_설정의_기준은_고정_입력이_켠_설정과_같다() throws Exception {
        ObjectNode want = (ObjectNode) fixture("config.json").deepCopy();
        want.set("sense", fixture("config.json").path("sense").deepCopy());
        ((ObjectNode) want.path("sense")).set("decision", fixture("decisions.json").path("decision"));
        ReminderCriteriaConfig config = ReminderCriteriaConfig.parse(want, mapper);
        assertEquals(config.senseDecision(), criteria.config().senseDecision());
    }

    @Test
    void 판정을_쓴_조회는_실험의_기대값과_순서까지_같다() throws Exception {
        assertEquals(42, seed().size());
        JsonNode all = fixture("decisions.json").path("pairs");
        assertEquals(51, all.size());
        assertEquals(42, insertDecisions());   // 한 질문만 답이 있는 9개는 행이 없다
        Set<String> scenarios = new HashSet<>();
        all.forEach(p -> scenarios.add(p.path("scenario").asString()));
        assertEquals(18, scenarios.size());
        Mockito.clearInvocations(decisions);
        assertEquals(51, assertCases("expected-decisions.json", this::api));
        // 조회마다 그 사용자의 그 노트의 판정만 읽는다
        Mockito.verify(decisions, Mockito.times(51)).forNote(Mockito.eq(userId), Mockito.any());
        Mockito.verify(decisions, Mockito.never()).forNote(Mockito.eq(otherId), Mockito.any());
    }

    @Test
    void 판정이_하나도_없으면_설정이_켜져_있어도_기존_기대값과_같다() throws Exception {
        seed();
        assertEquals(0, jdbc.queryForObject("select count(*) from reminder_sense_decision", Integer.class));
        assertEquals(51, assertCases("expected.json", this::api));
    }

    @Test
    void 설정을_끄면_표에_판정이_있어도_읽지_않고_기존_기대값과_같다() throws Exception {
        seed();
        assertEquals(42, insertDecisions());
        ObjectNode config;
        try (InputStream in = getClass().getResourceAsStream("/reminder/criteria.json")) {
            config = (ObjectNode) JsonMapper.builder().build().readTree(in);
        }
        assertFalse(config.path("sense").path("decision").path("enabled").asBoolean());   // 운영 기준 파일은 꺼져 있다
        ReminderService off = new ReminderService(features, users, noteService, dismissals, events, sources,
                new ReminderCriteria(ReminderCriteriaConfig.parse(config, mapper)), decisions);
        Mockito.clearInvocations(decisions);
        assertEquals(51, assertCases("expected.json", id -> mapper.valueToTree(off.list(userId, UUID.fromString(id)))));
        Mockito.verifyNoInteractions(decisions);
        // 같은 판정으로 켠 조회는 다르다(판정이 표시를 바꾼다)
        assertNotEquals(fixture("expected.json"), fixture("expected-decisions.json"));
    }

    @Test
    void 계정의_reminder_플래그가_꺼져_있으면_판정이_있어도_읽지_않고_빈_응답이다() throws Exception {
        List<UUID> notes = seed();
        insertDecisions();
        jdbc.update("update feature_flag set enabled=false where key='reminder'");
        Mockito.clearInvocations(decisions);
        for (UUID note : notes) {
            JsonNode body = api(note.toString());
            assertEquals(0, body.path("items").size(), note.toString());
        }
        Mockito.verifyNoInteractions(decisions);
    }

    @Test
    void 판정은_그_사용자의_행만_읽는다() throws Exception {
        seed();
        insertDecisions();
        UUID note = UUID.fromString(fixture("decisions.json").path("pairs").get(0).path("noteId").asString());
        assertFalse(decisions.forNote(userId, note).isEmpty());
        assertTrue(decisions.forNote(otherId, note).isEmpty());
        // 남의 노트의 조회는 노트 조회와 같은 404고 판정을 읽지 않는다
        Mockito.clearInvocations(decisions);
        call("GET", "/api/notes/" + note + "/reminders", null, otherBearer).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        Mockito.verifyNoInteractions(decisions);
    }
}
