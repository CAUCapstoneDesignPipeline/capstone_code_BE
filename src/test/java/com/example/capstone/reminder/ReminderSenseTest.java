package com.example.capstone.reminder;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteria.SensePair;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;
import com.example.capstone.reminder.domain.ReminderSense;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 다른 뜻 판정 쌍의 계산(ReminderCriteria.sensePairs)과 글 맞추기·해시·AI 입력 검사(ReminderSense)를 DB 없이 본다(#243, docs #77).
 * 같은 입력에서 기존 표시(marks)가 expected.json과 같은지도 본다(판정 쌍을 더해도 기존 결과는 그대로다).
 * <p>
 * sense-pairs.json을 만든 방법: AI 저장소(5f46833, 판정 경로는 268171a의 criteria.py)를 읽기만 하는 파이썬 스크립트로 만들었다.
 * <ol>
 *   <li>이 저장소의 reminder/parity/notes.json과 config.json을 읽고 config의 sense.decision.enabled만 true로, max_marks를 10^6으로 바꾼다.</li>
 *   <li>criteria.Decisions를 이어받아 lookup(note_id, key, source_id, current_text, source_text, prompt_version)이 받은 값을 (note_id, key)마다 적어 두고
 *       늘 (1.0, 1.0)을 돌려주는 기록기를 만든다. 모든 판정이 통과이므로 판정 경로의 후보가 곧 판정을 물은 쌍이고 순서는 표시 순서다.</li>
 *   <li>expected.json의 (noteId, dismissed) 경우마다 criteria.candidates(note, Corpus(notes), config, dismissed, decisions=기록기)를 부르고,
 *       후보마다 key, label, source.timing, current{start, end, surface}, 기록기가 받은 지금 문장, source{noteId, sentence{start, end, text}}를 적는다
 *       (기록기가 받은 예전 노트·예전 문장이 후보의 것과 같은지 스크립트가 확인했다).</li>
 * </ol>
 * 고정 입력이 바뀌면 같은 방법으로 다시 만든다. 손으로 고치지 않는다.
 */
class ReminderSenseTest {
    static final JsonMapper MAPPER = JsonMapper.builder().build();

    static JsonNode fixture(String name) {
        try (InputStream in = ReminderSenseTest.class.getResourceAsStream("/reminder/parity/" + name)) {
            return MAPPER.readTree(in);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    static ReminderCriteria criteria(boolean decision) {
        ObjectNode config = (ObjectNode) fixture("config.json");
        ((ObjectNode) config.path("sense").path("decision")).put("enabled", decision);
        return new ReminderCriteria(ReminderCriteriaConfig.parse(config, MAPPER));
    }

    static List<ReminderCriteria.Note> notes() {
        List<ReminderCriteria.Note> out = new ArrayList<>();
        for (JsonNode n : fixture("notes.json")) {
            List<ReminderCriteria.Concept> concepts = new ArrayList<>();
            for (JsonNode c : n.path("concepts")) {
                List<ReminderCriteria.Mention> mentions = new ArrayList<>();
                for (JsonNode m : c.path("mentions")) {
                    mentions.add(new ReminderCriteria.Mention(m.path("start").asInt(), m.path("end").asInt(), m.path("surface").asString()));
                }
                concepts.add(new ReminderCriteria.Concept(c.path("label").asString(), c.path("key").asString(), mentions));
            }
            out.add(new ReminderCriteria.Note(n.path("id").asString(), n.path("topic").isNull() ? null : n.path("topic").asString(),
                    n.path("when").isNull() ? null : n.path("when").asLong(), n.path("title").asString(), n.path("body").asString(), concepts, null));
        }
        return out;
    }

    static Set<String> dismissed(JsonNode c) {
        Set<String> out = new HashSet<>();
        c.path("dismissed").forEach(k -> out.add(k.asString()));
        return out;
    }

    @Test void 판정_쌍은_실험의_판정_경로가_물은_쌍과_같고_표시_순서다() {
        ReminderCriteria criteria = criteria(true);
        List<ReminderCriteria.Note> notes = notes();
        Map<String, ReminderCriteria.Note> byId = new LinkedHashMap<>();
        notes.forEach(n -> byId.put(n.id(), n));
        ReminderCriteria.Corpus corpus = new ReminderCriteria.Corpus(notes.stream().map(ReminderCriteria.Note::keys).toList());
        int total = 0;
        for (JsonNode c : fixture("sense-pairs.json").path("cases")) {
            String id = c.path("noteId").asString();
            List<SensePair> got = criteria.sensePairs(byId.get(id), corpus, byId, dismissed(c));
            List<String> want = new ArrayList<>();
            for (JsonNode p : c.path("pairs")) {
                want.add(String.join("|", p.path("key").asString(), p.path("label").asString(), p.path("timing").asString(),
                        p.path("current").path("start").asString(), p.path("current").path("end").asString(), p.path("current").path("surface").asString(),
                        p.path("currentSentence").asString(), p.path("source").path("noteId").asString(),
                        p.path("source").path("sentence").path("start").asString(), p.path("source").path("sentence").path("end").asString(),
                        p.path("source").path("sentence").path("text").asString()));
            }
            List<String> have = got.stream().map(p -> String.join("|", p.key(), p.label(), p.timing(), String.valueOf(p.current().start()),
                    String.valueOf(p.current().end()), p.current().surface(), p.currentSentence(), p.source().noteId(), String.valueOf(p.source().start()),
                    String.valueOf(p.source().end()), p.source().text())).toList();
            assertEquals(want, have, "노트 " + id + " 그만 보기 " + dismissed(c));
            total += got.size();
            // 판정 쌍의 예전 노트는 모두 senseSources가 고른 노트이고, 기존 sources는 그 부분집합이다.
            Set<String> sources = criteria.senseSources(id, corpus, dismissed(c));
            got.forEach(p -> assertTrue(sources.contains(p.source().noteId())));
            assertTrue(sources.containsAll(criteria.sources(id, corpus, dismissed(c))));
            // 본문은 senseSources가 고른 노트만 있어도 같은 쌍이다(서버의 두 단계 입력).
            Map<String, ReminderCriteria.Note> details = new LinkedHashMap<>();
            details.put(id, byId.get(id));
            sources.forEach(s -> details.put(s, byId.get(s)));
            assertEquals(got, criteria.sensePairs(byId.get(id), corpus, details, dismissed(c)));
        }
        assertTrue(total > 50, "고정 입력이 판정 쌍을 충분히 낸다: " + total);
    }

    @Test void 판정_쌍을_더해도_기존_표시는_기준_일치_결과와_같다() {
        List<ReminderCriteria.Note> notes = notes();
        Map<String, ReminderCriteria.Note> byId = new LinkedHashMap<>();
        notes.forEach(n -> byId.put(n.id(), n));
        for (boolean decision : new boolean[] {false, true}) {
            ReminderCriteria criteria = criteria(decision);
            for (JsonNode c : fixture("expected.json").path("cases")) {
                List<String> want = new ArrayList<>();
                for (JsonNode m : c.path("marks")) {
                    want.add(m.path("key").asString() + "|" + m.path("label").asString() + "|" + m.path("timing").asString() + "|"
                            + m.path("current").path("start").asInt() + "|" + m.path("current").path("end").asInt() + "|" + m.path("source").path("noteId").asString()
                            + "|" + m.path("source").path("sentence").path("start").asInt() + "|" + m.path("source").path("sentence").path("text").asString());
                }
                List<String> have = criteria.marks(byId.get(c.path("noteId").asString()), notes, dismissed(c)).stream()
                        .map(m -> m.key() + "|" + m.label() + "|" + m.timing() + "|" + m.current().start() + "|" + m.current().end() + "|" + m.source().noteId()
                                + "|" + m.source().start() + "|" + m.source().text()).toList();
                assertEquals(want, have);
            }
        }
    }

    @Test void 판정_쌍은_6번_기준에_떨어지는_예전_노트도_고르고_그만_보기와_언급_없는_키워드는_빠진다() {
        ReminderCriteria criteria = ReminderCriteriaTest.production();
        String old = "교착 상태는 프로세스들이 서로 가진 자원을 기다리며 멈춘 상태이다.";
        String now = "교착 상태가 생기면 한쪽 트랜잭션을 되돌린다.";
        ReminderCriteria.Note o = ReminderCriteriaTest.note("o", "os", 1L, "동기화", old, "교착 상태", "프로세스");
        ReminderCriteria.Note n = ReminderCriteriaTest.note("n", "db", 2L, "잠금", now, "교착 상태", "트랜잭션", "없는 키워드");
        // 두 노트가 함께 가진 개념이 없어 6번 기준(같이 나오는 개념의 겹침)에 떨어진다: 표시는 없다.
        assertTrue(criteria.marks(n, List.of(n, o), Set.of()).isEmpty());
        ReminderCriteria.Corpus corpus = new ReminderCriteria.Corpus(List.of(n.keys(), o.keys()));
        List<SensePair> pairs = criteria.sensePairs(n, corpus, Map.of("n", n, "o", o), Set.of());
        assertEquals(1, pairs.size());
        SensePair p = pairs.getFirst();
        assertEquals("교착 상태", p.key());
        assertEquals(now, p.currentSentence());
        assertEquals(old, p.source().text());
        assertEquals("o", p.source().noteId());
        assertEquals("earlier", p.timing());
        assertEquals(ReminderSense.hash(now, old), p.sentenceSha256());
        assertEquals(List.of(p.mark()), List.of(new ReminderCriteria.Mark("교착 상태", "교착 상태", "earlier", p.current(), p.source(), 0.0, 1)));
        assertTrue(criteria.sensePairs(n, corpus, Map.of("n", n, "o", o), Set.of("교착 상태")).isEmpty());
        assertEquals(Set.of("o"), criteria.senseSources("n", corpus, Set.of()));
        assertEquals(Set.of(), criteria.sources("n", corpus, Set.of()));
    }

    @Test void 문장은_줄바꿈을_하나씩_공백으로_바꾸고_600자에서_자른다() {
        assertEquals("a b c d  e", ReminderSense.fit("a\r\nb\nc\rd\n\ne"));
        assertEquals("  앞뒤 공백과 **굵게** 그대로  ", ReminderSense.fit("  앞뒤 공백과 **굵게** 그대로  "));
        String emoji = "😀".repeat(601);
        String fitted = ReminderSense.fit(emoji);
        assertEquals(600, fitted.codePointCount(0, fitted.length()));
        assertEquals("😀".repeat(600), fitted);
        assertEquals("가 나", ReminderSense.oneLine("가\r\n나"));
        assertEquals("가".repeat(600), ReminderSense.fit("가".repeat(600)));
    }

    @Test void 해시는_맞춘_두_문장을_LF로_이은_글의_SHA_256이다() {
        // 기대값은 파이썬 hashlib.sha256("가 나\n다".encode()).hexdigest()
        assertEquals("582c406f210728d2bdb9c2cd9c28ff80ccc467bb215d68f3ea9ac09d1009b581", ReminderSense.hash("가\n나", "다"));
        assertEquals("582c406f210728d2bdb9c2cd9c28ff80ccc467bb215d68f3ea9ac09d1009b581", ReminderSense.hash("가\r\n나", "다"));
        assertEquals("d16534db5653e7844ff323f1103f6c637a6a9607e3d231807ad78820c20caef5", ReminderSense.hash("😀".repeat(700), "x"));
        assertNotEquals(ReminderSense.hash("가", "나다"), ReminderSense.hash("가나", "다"));
    }

    @Test void 쓸_수_있는_판정은_쌍과_해시와_질문_판이_같은_것이고_모델은_보지_않는다() {
        ReminderCriteria.Note o = ReminderCriteriaTest.note("o", "os", 1L, "동기화", "교착 상태는 서로 기다리며 멈춘 상태이다.", "교착 상태");
        ReminderCriteria.Note n = ReminderCriteriaTest.note("n", "db", 2L, "잠금", "교착 상태가 생긴다.", "교착 상태");
        ReminderCriteria criteria = ReminderCriteriaTest.production();
        SensePair p = criteria.sensePairs(n, new ReminderCriteria.Corpus(List.of(n.keys(), o.keys())), Map.of("n", n, "o", o), Set.of()).getFirst();
        var good = new ReminderSense.Decision("교착 상태", "o", p.sentenceSha256(), "reminder-sense-1", 0.9, 0.8);
        assertEquals(good, ReminderSense.usable(p, ReminderSense.byPair(List.of(good)), "reminder-sense-1"));
        assertNull(ReminderSense.usable(p, ReminderSense.byPair(List.of(good)), "reminder-sense-2"));
        assertNull(ReminderSense.usable(p, ReminderSense.byPair(List.of(new ReminderSense.Decision("교착 상태", "o", "0".repeat(64), "reminder-sense-1", 0.9, 0.8))),
                "reminder-sense-1"));
        assertNull(ReminderSense.usable(p, ReminderSense.byPair(List.of(new ReminderSense.Decision("교착 상태", "x", p.sentenceSha256(), "reminder-sense-1", 0.9, 0.8))),
                "reminder-sense-1"));
        assertEquals(List.of(), ReminderSense.undecided(List.of(p), List.of(good), "reminder-sense-1"));
        assertEquals(List.of(p), ReminderSense.undecided(List.of(p), List.of(good), "reminder-sense-2"));
        var setting = new ReminderCriteriaConfig.SenseDecision(true, "reminder-sense-1", 0.3, 0.3);
        assertTrue(ReminderSense.passes(new ReminderSense.Decision("k", "o", "h", "v", 0.3, 0.3), setting));
        assertFalse(ReminderSense.passes(new ReminderSense.Decision("k", "o", "h", "v", 0.29, 0.9), setting));
        assertFalse(ReminderSense.passes(new ReminderSense.Decision("k", "o", "h", "v", 0.9, 0.29), setting));
    }

    /** 계약(docs api/ai-openapi.yaml decideReminderSenses)의 예시 요청·응답. */
    static final String EXAMPLE_REQUEST = """
            {"context":{"runId":"00000000-0000-4000-8000-000000000301","attemptId":"00000000-0000-4000-8000-000000000302","callId":"00000000-0000-4000-8000-000000000303"},
             "pairs":[{"pairId":"00000000-0000-4000-8000-000000000311","keyword":"교착 상태",
               "current":{"topicName":"데이터베이스","title":"트랜잭션과 잠금","sentence":"교착 상태가 생기면 한쪽 트랜잭션을 되돌린다."},
               "earlier":{"topicName":"운영체제","title":"프로세스 동기화","sentence":"교착 상태는 프로세스들이 서로 가진 자원을 기다리며 영원히 멈춰 있는 상태이다."}},
              {"pairId":"00000000-0000-4000-8000-000000000312","keyword":"오류 검출",
               "current":{"topicName":"컴파일러","title":"구문 분석","sentence":"오류 검출 뒤에는 동기화 토큰까지 건너뛰어 분석을 이어 간다."},
               "earlier":{"topicName":"컴퓨터통신","title":"데이터 링크 계층","sentence":"오류 검출은 수신한 프레임의 비트가 전송 중에 바뀌었는지 확인하는 기능이다."}}]}
            """;
    static final String EXAMPLE_RESPONSE = """
            {"context":{"runId":"00000000-0000-4000-8000-000000000301","attemptId":"00000000-0000-4000-8000-000000000302","callId":"00000000-0000-4000-8000-000000000303"},
             "meta":{"profileVersion":"reminder-sense-decisions-1","provider":"fixture","model":"reminder-sense-model","modelRevision":"fixture-revision-1",
               "promptVersion":"reminder-sense-1","schemaVersion":"1.0","preprocessingVersion":"reminder-sense-input-1","durationMs":420},
             "decisions":[{"pairId":"00000000-0000-4000-8000-000000000311","sense":0.93,"explains":0.88},
               {"pairId":"00000000-0000-4000-8000-000000000312","sense":0.04,"explains":0.81}],
             "usage":{"inputTokens":1252,"outputTokens":0}}
            """;

    @Test void 스키마_사본은_계약의_예시를_받고_계약이_거절하는_요청과_응답을_거절한다() {
        var schemas = new com.example.capstone.analysis.client.AiSchemaValidator(MAPPER);
        schemas.validate("ReminderSenseRequest", MAPPER.readTree(EXAMPLE_REQUEST));
        schemas.validate("ReminderSenseResponse", MAPPER.readTree(EXAMPLE_RESPONSE));
        ObjectNode noUsage = (ObjectNode) MAPPER.readTree(EXAMPLE_RESPONSE);
        noUsage.remove("usage");
        schemas.validate("ReminderSenseResponse", noUsage);
        List<java.util.function.Consumer<ObjectNode>> badRequests = List.of(
                q -> ((ObjectNode) q.path("pairs").get(0)).put("keyword", "교착\n상태"),
                q -> ((ObjectNode) q.path("pairs").get(0).path("current")).put("sentence", "가".repeat(601)),
                q -> ((ObjectNode) q.path("pairs").get(0).path("current")).put("title", ""),
                q -> ((ObjectNode) q.path("context")).put("userId", "00000000-0000-4000-8000-000000000999"),
                q -> ((ObjectNode) q.path("pairs").get(0)).put("noteId", "00000000-0000-4000-8000-000000000999"),
                q -> { var pairs = (tools.jackson.databind.node.ArrayNode) q.path("pairs"); var one = pairs.get(0); for (int i = 0; i < 39; i++) pairs.add(one.deepCopy()); },
                q -> ((tools.jackson.databind.node.ArrayNode) q.path("pairs")).removeAll());
        for (var change : badRequests) {
            ObjectNode q = (ObjectNode) MAPPER.readTree(EXAMPLE_REQUEST);
            change.accept(q);
            assertThrows(com.example.capstone.analysis.client.AiCallException.class, () -> schemas.validate("ReminderSenseRequest", q));
        }
        List<java.util.function.Consumer<ObjectNode>> badResponses = List.of(
                r -> ((ObjectNode) r.path("decisions").get(0)).put("sense", -0.1),
                r -> ((ObjectNode) r.path("decisions").get(0)).remove("explains"),
                r -> ((ObjectNode) r.path("meta")).put("schemaVersion", "2.0"),
                r -> r.put("pass", true));
        for (var change : badResponses) {
            ObjectNode r = (ObjectNode) MAPPER.readTree(EXAMPLE_RESPONSE);
            change.accept(r);
            assertThrows(com.example.capstone.analysis.client.AiCallException.class, () -> schemas.validate("ReminderSenseResponse", r));
        }
    }

    @Test void AI가_거절하는_제어_문자와_키워드의_큰따옴표를_가린다() {
        assertTrue(ReminderSense.acceptableText("탭은\t받는다 ẞ ς"));
        for (String bad : List.of("\u0000", "\u0008", "\u000b", "\u000c", "\u001f", "\u0085", "\u2028", "\u2029")) {
            assertFalse(ReminderSense.acceptableText("앞" + bad + "뒤"), Integer.toHexString(bad.charAt(0)));
        }
        assertTrue(ReminderSense.acceptableKeyword("교착 상태"));
        assertTrue(ReminderSense.acceptableKeyword("“굽은 따옴표”"));
        assertFalse(ReminderSense.acceptableKeyword("\"교착\" 상태"));
        assertFalse(ReminderSense.acceptableKeyword("교착\u2028상태"));
    }

    @Test void 키워드_겹침은_AI의_casefold와_공백_접기보다_좁지_않게_접는다() {
        // 파이썬 " ".join(k.split()).casefold()가 같게 보는 것은 같다
        assertEquals(ReminderSense.foldKeyword("STRASSE"), ReminderSense.foldKeyword("straße"));
        assertEquals(ReminderSense.foldKeyword("ẞ"), ReminderSense.foldKeyword("ss"));
        assertEquals(ReminderSense.foldKeyword("ΟΔΟΣ"), ReminderSense.foldKeyword("οδοσ"));
        assertEquals(ReminderSense.foldKeyword("οδος"), ReminderSense.foldKeyword("ΟΔΟΣ"));
        assertEquals(ReminderSense.foldKeyword("ﬁle"), ReminderSense.foldKeyword("FILE"));
        assertEquals(ReminderSense.foldKeyword("Round Robin"), ReminderSense.foldKeyword("  round\u00a0\u3000 robin "));
        assertEquals("round robin", ReminderSense.foldKeyword(" Round \t Robin "));
        // 파이썬 casefold는 터키어 ı와 i를 다르게 보지만 여기서는 같게 본다(더 넓게 접어 더 많이 뺀다)
        assertEquals(ReminderSense.foldKeyword("ı"), ReminderSense.foldKeyword("i"));
        assertNotEquals(ReminderSense.foldKeyword("교착 상태"), ReminderSense.foldKeyword("교착상태"));
    }
}
