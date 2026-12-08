package com.example.capstone.reminder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteria.Mark;
import com.example.capstone.reminder.domain.ReminderCriteria.SensePair;
import com.example.capstone.reminder.domain.ReminderSense;
import com.example.capstone.reminder.domain.ReminderSense.Decision;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 저장된 판정을 쓰는 표시(ReminderCriteria.marks의 판정 경로)를 DB 없이 본다(#243, docs #77). 정본은 AI experiments/reminder/criteria.py의
 * marks(..., decisions=)이고, 고정 입력 decisions.json의 판정을 서버가 저장하는 모양(해시)으로 바꿔 넣었을 때 expected-decisions.json과 순서까지 같은지 본다.
 * 그 밖에 판정 통과·탈락·없음·낡음·질문 판이 다름, 그만 보기와의 조합, 5개 상한에서의 순서를 고정 입력의 노트로 하나씩 본다.
 */
class ReminderSenseDecisionTest {
    static final String PROMPT = "reminder-sense-1";

    final ReminderCriteria on = ReminderSenseTest.criteria(true);
    final ReminderCriteria off = ReminderSenseTest.criteria(false);
    final List<ReminderCriteria.Note> notes = ReminderSenseTest.notes();
    final Map<String, ReminderCriteria.Note> byId = byId(notes);
    final ReminderCriteria.Corpus corpus = new ReminderCriteria.Corpus(notes.stream().map(ReminderCriteria.Note::keys).toList());

    static Map<String, ReminderCriteria.Note> byId(List<ReminderCriteria.Note> notes) {
        Map<String, ReminderCriteria.Note> out = new LinkedHashMap<>();
        notes.forEach(n -> out.put(n.id(), n));
        return out;
    }

    /** 서버가 읽는 만큼의 노트(지금 노트와 senseSources)만 본문까지 준다. */
    List<Mark> marks(ReminderCriteria criteria, String noteId, Set<String> dismissed, Map<List<String>, Decision> stored) {
        Map<String, ReminderCriteria.Note> details = new LinkedHashMap<>();
        details.put(noteId, byId.get(noteId));
        (stored.isEmpty() ? criteria.sources(noteId, corpus, dismissed) : criteria.senseSources(noteId, corpus, dismissed))
                .forEach(id -> details.put(id, byId.get(id)));
        return criteria.marks(byId.get(noteId), corpus, details, dismissed, stored);
    }

    /** decisions.json의 한 노트의 판정을 서버가 저장하는 모양으로. 두 확률이 모두 있는 것만 저장한다. */
    static Map<List<String>, Decision> stored(String noteId) {
        List<Decision> out = new ArrayList<>();
        for (JsonNode p : ReminderSenseTest.fixture("decisions.json").path("pairs")) {
            if (!p.path("noteId").asString().equals(noteId) || p.path("sense").isNull() || p.path("explains").isNull()) {
                continue;
            }
            out.add(new Decision(p.path("key").asString(), p.path("sourceNoteId").asString(),
                    ReminderSense.hash(p.path("currentSentence").asString(), p.path("sourceSentence").asString()), p.path("promptVersion").asString(),
                    p.path("sense").asDouble(), p.path("explains").asDouble()));
        }
        return ReminderSense.byPair(out);
    }

    static String line(Mark m) {
        return m.key() + "|" + m.label() + "|" + m.timing() + "|" + m.current().start() + "|" + m.current().end() + "|" + m.current().surface() + "|"
                + m.source().noteId() + "|" + m.source().start() + "|" + m.source().end() + "|" + m.source().text();
    }

    static List<String> expected(JsonNode c) {
        List<String> want = new ArrayList<>();
        for (JsonNode m : c.path("marks")) {
            JsonNode s = m.path("source").path("sentence");
            want.add(m.path("key").asString() + "|" + m.path("label").asString() + "|" + m.path("timing").asString() + "|"
                    + m.path("current").path("start").asInt() + "|" + m.path("current").path("end").asInt() + "|" + m.path("current").path("surface").asString()
                    + "|" + m.path("source").path("noteId").asString() + "|" + s.path("start").asInt() + "|" + s.path("end").asInt() + "|" + s.path("text").asString());
        }
        return want;
    }

    @Test void 고정_입력의_판정으로_낸_표시는_실험의_기대값과_순서까지_같다() {
        int cases = 0;
        int shown = 0;
        for (JsonNode c : ReminderSenseTest.fixture("expected-decisions.json").path("cases")) {
            String id = c.path("noteId").asString();
            Set<String> dismissed = ReminderSenseTest.dismissed(c);
            List<String> have = marks(on, id, dismissed, stored(id)).stream().map(ReminderSenseDecisionTest::line).toList();
            assertEquals(expected(c), have, "노트 " + id + " 그만 보기 " + dismissed);
            shown += have.size();
            cases++;
        }
        assertEquals(51, cases);
        assertEquals(47, shown);
    }

    @Test void 판정_사용_설정이_꺼져_있으면_저장된_판정이_있어도_판정_없는_계산과_같다() {
        for (JsonNode c : ReminderSenseTest.fixture("expected.json").path("cases")) {
            String id = c.path("noteId").asString();
            Set<String> dismissed = ReminderSenseTest.dismissed(c);
            List<Mark> plain = off.marks(byId.get(id), notes, dismissed);
            assertEquals(plain, marks(off, id, dismissed, stored(id)), id);
        }
    }

    @Test void 판정이_하나도_없으면_설정이_켜져_있어도_꺼진_계산과_같다() {
        for (JsonNode c : ReminderSenseTest.fixture("expected.json").path("cases")) {
            String id = c.path("noteId").asString();
            Set<String> dismissed = ReminderSenseTest.dismissed(c);
            List<String> want = expected(c);
            assertEquals(want, marks(on, id, dismissed, Map.of()).stream().map(ReminderSenseDecisionTest::line).toList(), id);
        }
    }

    // ---- 판정 하나씩 ----

    /** 판정 쌍이 여섯 개 넘는 노트. 5개 상한과 순서를 본다. */
    SensePair[] pairsOfBusiestNote(String[] idOut) {
        String best = null;
        List<SensePair> bestPairs = List.of();
        for (ReminderCriteria.Note n : notes) {
            Map<String, ReminderCriteria.Note> details = byId;
            List<SensePair> pairs = on.sensePairs(n, corpus, details, Set.of());
            if (pairs.size() > bestPairs.size()) {
                best = n.id();
                bestPairs = pairs;
            }
        }
        idOut[0] = best;
        return bestPairs.toArray(new SensePair[0]);
    }

    static Decision decision(SensePair pair, double sense, double explains) {
        return new Decision(pair.key(), pair.source().noteId(), pair.sentenceSha256(), PROMPT, sense, explains);
    }

    static Map<List<String>, Decision> stored(Decision... decisions) {
        return ReminderSense.byPair(List.of(decisions));
    }

    @Test void 두_확률이_문턱_이상이면_통과하고_하나라도_미만이면_그_키워드는_표시하지_않는다() {
        String[] id = new String[1];
        SensePair[] pairs = pairsOfBusiestNote(id);
        assertTrue(pairs.length > 5, "고정 입력에 판정 쌍이 여섯 개 넘는 노트가 있다: " + pairs.length);
        SensePair target = pairs[0];
        double[][] passing = {{0.9, 0.9}, {0.91, 0.91}, {1.0, 1.0}};
        for (double[] p : passing) {
            List<Mark> got = marks(on, id[0], Set.of(), stored(decision(target, p[0], p[1])));
            assertTrue(got.stream().anyMatch(m -> m.key().equals(target.key())), p[0] + "," + p[1]);
        }
        double[][] failing = {{0.89, 0.95}, {0.95, 0.89}, {0.0, 0.0}, {0.8999999, 0.9}};
        for (double[] p : failing) {
            List<Mark> got = marks(on, id[0], Set.of(), stored(decision(target, p[0], p[1])));
            assertTrue(got.stream().noneMatch(m -> m.key().equals(target.key())), p[0] + "," + p[1]);
        }
    }

    @Test void 판정이_통과시킨_쌍은_그_쌍의_예전_노트와_문장이_그대로_표시가_된다() {
        String[] id = new String[1];
        SensePair target = pairsOfBusiestNote(id)[0];
        List<Mark> got = marks(on, id[0], Set.of(), stored(decision(target, 0.9, 0.9)));
        Mark shown = got.stream().filter(m -> m.key().equals(target.key())).findFirst().orElseThrow();
        assertEquals(target.mark(), shown);
    }

    @Test void 낡은_판정과_다른_질문_판의_판정은_없는_것과_같다() {
        String[] id = new String[1];
        SensePair target = pairsOfBusiestNote(id)[0];
        List<Mark> none = marks(on, id[0], Set.of(), Map.of());
        // 문장이 바뀐 낡은 판정(해시가 다르다)과 다른 질문 판의 판정은 거르는 값이어도 쓰이지 않는다
        Decision stale = new Decision(target.key(), target.source().noteId(), ReminderSense.hash(target.currentSentence() + " ", target.source().text()), PROMPT, 0.0, 0.0);
        Decision otherPrompt = new Decision(target.key(), target.source().noteId(), target.sentenceSha256(), "reminder-sense-0", 0.0, 0.0);
        assertEquals(none, marks(on, id[0], Set.of(), stored(stale)));
        assertEquals(none, marks(on, id[0], Set.of(), stored(otherPrompt)));
        // 통과하는 값이어도 쓰이지 않으므로 6번 기준이 거른 쌍은 여전히 표시되지 않는다
        Decision staleOpen = new Decision(target.key(), target.source().noteId(), "0".repeat(64), PROMPT, 1.0, 1.0);
        assertEquals(none, marks(on, id[0], Set.of(), stored(staleOpen)));
    }

    @Test void 가장_좋은_쌍이_아닌_예전_노트의_판정은_쓰이지_않는다() {
        String[] id = new String[1];
        SensePair target = pairsOfBusiestNote(id)[0];
        String other = "00000000-0000-0000-0000-000000000000";
        Decision elsewhere = new Decision(target.key(), other, target.sentenceSha256(), PROMPT, 0.0, 0.0);
        assertEquals(marks(on, id[0], Set.of(), Map.of()), marks(on, id[0], Set.of(), stored(elsewhere)));
    }

    @Test void 그만_보기한_키워드는_통과하는_판정이_있어도_표시하지_않는다() {
        String[] id = new String[1];
        SensePair target = pairsOfBusiestNote(id)[0];
        Set<String> dismissed = Set.of(target.key());
        List<Mark> got = marks(on, id[0], dismissed, stored(decision(target, 1.0, 1.0)));
        assertTrue(got.stream().noneMatch(m -> m.key().equals(target.key())));
        assertEquals(marks(on, id[0], dismissed, Map.of()), got);
    }

    @Test void 판정이_모두_통과면_표시_순서의_앞_다섯_개이고_앞의_쌍이_탈락하면_뒤의_쌍이_올라온다() {
        String[] id = new String[1];
        SensePair[] pairs = pairsOfBusiestNote(id);
        Decision[] all = new Decision[pairs.length];
        for (int i = 0; i < pairs.length; i++) {
            all[i] = decision(pairs[i], 1.0, 1.0);
        }
        List<String> order = new ArrayList<>();
        for (SensePair pair : pairs) {
            order.add(pair.key());
        }
        assertEquals(order.subList(0, 5), marks(on, id[0], Set.of(), stored(all)).stream().map(Mark::key).toList());
        // 둘째 쌍을 탈락시키면 여섯째 쌍이 다섯째로 올라온다. 순서는 그대로다
        Decision[] withFail = all.clone();
        withFail[1] = decision(pairs[1], 0.0, 1.0);
        List<String> want = new ArrayList<>(order);
        want.remove(1);
        assertEquals(want.subList(0, 5), marks(on, id[0], Set.of(), stored(withFail)).stream().map(Mark::key).toList());
        // 그만 보기와 함께: 첫 쌍을 그만 보면 쌍 목록이 달라지므로 그만 본 뒤의 쌍으로 다시 센다
        Set<String> dismissed = Set.of(pairs[0].key());
        List<SensePair> after = on.sensePairs(byId.get(id[0]), corpus, byId, dismissed);
        Decision[] open = after.stream().map(p -> decision(p, 1.0, 1.0)).toArray(Decision[]::new);
        assertEquals(after.stream().map(SensePair::key).limit(5).toList(), marks(on, id[0], dismissed, stored(open)).stream().map(Mark::key).toList());
    }

    @Test void 다른_사용자의_판정을_넣어도_키가_다르면_섞이지_않는다() {
        // 판정은 (키워드, 예전 노트)로만 찾는다. 서버는 이 사용자·이 노트의 판정만 읽어 넘긴다(통합 시험이 표 수준에서 본다)
        Map<List<String>, Decision> mixed = new HashMap<>();
        String[] id = new String[1];
        SensePair target = pairsOfBusiestNote(id)[0];
        mixed.put(List.of("다른 키워드", target.source().noteId()), new Decision("다른 키워드", target.source().noteId(), target.sentenceSha256(), PROMPT, 0.0, 0.0));
        assertEquals(marks(on, id[0], Set.of(), Map.of()), marks(on, id[0], Set.of(), mixed));
    }
}
