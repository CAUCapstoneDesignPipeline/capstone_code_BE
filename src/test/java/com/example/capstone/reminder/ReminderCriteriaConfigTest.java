package com.example.capstone.reminder;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;
import com.example.capstone.reminder.domain.ReminderPattern;
import static org.junit.jupiter.api.Assertions.*;

/** 기준 설정(reminder/criteria.json)을 읽는 규칙: 기본값, 모르는 이름, 서버가 옮기지 않은 경로, 옮길 수 없는 정규식. */
class ReminderCriteriaConfigTest {
    static final JsonMapper MAPPER = JsonMapper.builder().build();

    static ObjectNode production() throws Exception {
        try (InputStream in = ReminderCriteriaConfigTest.class.getResourceAsStream("/reminder/criteria.json")) {
            return (ObjectNode) MAPPER.readTree(in);
        }
    }

    static ReminderCriteriaConfig parse(JsonNode config) {
        return ReminderCriteriaConfig.parse(config, MAPPER);
    }

    @Test void 서버가_쓰는_설정은_운영_기준_값이다() throws Exception {
        ReminderCriteriaConfig config = parse(production());
        assertEquals("production", config.name());
        assertEquals(5, config.maxMarks());
        assertEquals(0, config.window());
        assertEquals(ReminderCriteriaConfig.TERM, config.timingSource());
        assertEquals(5, config.minHub());
        assertEquals(0.15, config.hubRatio());
        assertEquals(4, config.maxTopics());
        assertEquals(2, config.minChars());
        assertEquals(5, config.hangulSingleMinChars());
        assertTrue(config.skipHeadings());
        assertEquals(2, config.skipPatterns().size());
        assertEquals(6, config.definitionPatterns().size());
        assertEquals(1.0, config.titleWeight());
        assertEquals(15, config.maxDf());
        assertEquals(0.035, config.minTopicOverlap());
        assertEquals(0.02, config.minKeyContext());
        assertTrue(config.senseOn());
        assertEquals(List.of("title_or_heading", "bold", "mentions"), config.rankCurrent());
        // 다른 뜻 판정은 꺼진 채 들어갔다
        assertEquals(new ReminderCriteriaConfig.SenseDecision(false, "reminder-sense-1", 0.9, 0.9), config.senseDecision());
    }

    @Test void 다른_뜻_판정_설정은_없으면_꺼짐이고_값은_모양을_검사한다() throws Exception {
        ObjectNode noDecision = production();
        ((ObjectNode) noDecision.path("sense")).remove("decision");
        assertEquals(new ReminderCriteriaConfig.SenseDecision(false, "reminder-sense-1", 0.9, 0.9), parse(noDecision).senseDecision());
        ObjectNode partial = production();
        ((ObjectNode) partial.path("sense").path("decision")).removeAll().put("enabled", true);
        assertEquals(new ReminderCriteriaConfig.SenseDecision(true, "reminder-sense-1", 0.9, 0.9), parse(partial).senseDecision());
        ObjectNode custom = production();
        ((ObjectNode) custom.path("sense").path("decision")).put("enabled", true).put("prompt_version", "reminder-sense-2")
                .put("min_sense", 0).put("min_explains", 1);
        assertEquals(new ReminderCriteriaConfig.SenseDecision(true, "reminder-sense-2", 0.0, 1.0), parse(custom).senseDecision());
        // 판정 설정을 바꿔도 다른 값은 그대로다
        assertEquals(production().path("sense").path("max_df").asInt(), parse(custom).maxDf());

        ObjectNode typo = production();
        ((ObjectNode) typo.path("sense").path("decision")).put("min_sences", 0.5);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> parse(typo)).getMessage().contains("sense.decision.min_sences"));
        for (String[] bad : new String[][] {
                {"enabled", "\"true\""}, {"enabled", "1"}, {"enabled", "null"},
                {"prompt_version", "\"\""}, {"prompt_version", "1"}, {"prompt_version", "null"},
                {"min_sense", "-0.01"}, {"min_sense", "1.01"}, {"min_sense", "\"0.3\""}, {"min_sense", "true"}, {"min_sense", "null"},
                {"min_explains", "-1"}, {"min_explains", "2"}, {"min_explains", "\"0.3\""}, {"min_explains", "false"}, {"min_explains", "null"}}) {
            ObjectNode config = production();
            ((ObjectNode) config.path("sense").path("decision")).set(bad[0], MAPPER.readTree(bad[1]));
            assertThrows(IllegalArgumentException.class, () -> parse(config), bad[0] + "=" + bad[1]);
        }
        ObjectNode notObject = production();
        ((ObjectNode) notObject.path("sense")).put("decision", true);
        assertThrows(IllegalArgumentException.class, () -> parse(notObject));
    }

    @Test void 빠진_값은_실험의_기본값이고_모르는_이름은_거절한다() throws Exception {
        ObjectNode config = production();
        ((ObjectNode) config.path("timing")).remove("window");
        assertEquals(0, parse(config).window());
        ObjectNode noRank = production();
        noRank.remove("rank");
        assertEquals(List.of(), parse(noRank).rankCurrent());
        ObjectNode typo = production();
        ((ObjectNode) typo.path("timing")).put("windows", 600);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> parse(typo)).getMessage().contains("timing.windows"));
        // explained.title의 기본값은 token이라 서버가 옮기지 않은 경로다
        ObjectNode noTitle = production();
        ((ObjectNode) noTitle.path("explained")).remove("title");
        assertThrows(IllegalArgumentException.class, () -> parse(noTitle));
        ObjectNode wrongType = production();
        wrongType.put("max_marks", "5");
        assertThrows(IllegalArgumentException.class, () -> parse(wrongType));
    }

    @Test void 서버가_옮기지_않은_경로를_켜면_조용히_무시하지_않고_실패한다() throws Exception {
        List<String[]> cases = List.of(
                new String[] {"explained", "title", "\"token\""},
                new String[] {"explained", "heading_max_level", "2"},
                new String[] {"explained", "mention_top_k", "3"},
                new String[] {"explained", "min_mentions", "2"},
                new String[] {"explained", "definition", "false"},
                new String[] {"sentence", "mode", "\"definition_first\""},
                new String[] {"sentence", "min_chars", "10"},
                new String[] {"shape", "single_token_min_chars", "3"},
                new String[] {"shape", "ascii_min_chars", "3"},
                new String[] {"shape", "deny", "[\"데이터\"]"},
                new String[] {"score", "min", "0.5"},
                new String[] {"sense", "min_shared", "1"});
        for (String[] c : cases) {
            ObjectNode config = production();
            ((ObjectNode) config.path(c[0])).set(c[1], MAPPER.readTree(c[2]));
            assertThrows(IllegalArgumentException.class, () -> parse(config), c[0] + "." + c[1]);
        }
        for (String weight : List.of("heading", "definition", "mentions", "bold")) {
            ObjectNode config = production();
            ((ObjectNode) config.path("score").path("weights")).put(weight, 0.5);
            assertThrows(IllegalArgumentException.class, () -> parse(config), weight);
        }
        // 켜진 경로의 문턱은 바꿀 수 있다
        ObjectNode wider = production();
        ((ObjectNode) wider.path("sense")).put("min_topic_overlap", 0.0).put("min_key_context", 0.0);
        ((ObjectNode) wider.path("common")).putNull("max_topics");
        wider.put("max_marks", 8);
        ReminderCriteriaConfig config = parse(wider);
        assertFalse(config.senseOn());
        assertNull(config.maxTopics());
        assertEquals(8, config.maxMarks());
    }

    @Test void 시점의_출처는_term이나_created이고_실험의_기본값_when은_서버가_받지_않는다() throws Exception {
        ObjectNode created = production();
        ((ObjectNode) created.path("timing")).put("source", "created").put("window", 600);
        assertEquals(ReminderCriteriaConfig.CREATED, parse(created).timingSource());
        assertEquals(600, parse(created).window());
        // 빠지면 실험의 기본값 when이라 서버가 채울 값을 정하지 않은 설정이다
        ObjectNode missing = production();
        missing.remove("timing");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> parse(missing)).getMessage().contains("timing.source"));
        for (String bad : List.of("\"when\"", "\"Term\"", "\"\"", "1", "null")) {
            ObjectNode config = production();
            ((ObjectNode) config.path("timing")).set("source", MAPPER.readTree(bad));
            assertThrows(IllegalArgumentException.class, () -> parse(config), bad);
        }
    }

    @Test void 지금_노트의_비중_순서는_정해진_이름만_겹치지_않게_받는다() throws Exception {
        for (String ok : List.of("[]", "[\"title\"]", "[\"heading\",\"bold\",\"mentions\",\"title\",\"title_or_heading\"]")) {
            ObjectNode config = production();
            ((ObjectNode) config.path("rank")).set("current", MAPPER.readTree(ok));
            assertEquals(MAPPER.readTree(ok).size(), parse(config).rankCurrent().size(), ok);
        }
        for (String bad : List.of("[\"titles\"]", "[\"bold\",\"bold\"]", "[\"score\"]", "[1]", "\"bold\"", "null")) {
            ObjectNode config = production();
            ((ObjectNode) config.path("rank")).set("current", MAPPER.readTree(bad));
            assertThrows(IllegalArgumentException.class, () -> parse(config), bad);
        }
        ObjectNode typo = production();
        ((ObjectNode) typo.path("rank")).putArray("previous");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> parse(typo)).getMessage().contains("rank.previous"));
    }

    @Test void 정규식은_파이썬과_뜻이_같게_옮기고_옮길_수_없는_문법은_거절한다() throws Exception {
        // \s는 파이썬 isspace(\u001c 포함), \d는 유니코드 숫자, . 과 $ 는 \n만 줄 끝으로 본다
        assertTrue(ReminderPattern.plain("a\\sb").find("a\u001cb"));
        assertTrue(ReminderPattern.plain("^\\d+$").find("１２"));
        assertTrue(ReminderPattern.plain("a.b").find("a\rb"));
        assertFalse(ReminderPattern.plain("a.b").find("a\nb"));
        assertTrue(ReminderPattern.plain("끝$").find("끝\n"));
        // 파이썬이 글자로 보는 { 와 [ 안의 [
        assertTrue(ReminderPattern.plain("{K}").find("{K}"));
        assertTrue(ReminderPattern.plain("[[]").find("["));
        // 키워드는 글자 그대로 들어간다
        assertTrue(ReminderPattern.definition("^{K}\\s*[:：]").withKey("c++ (언어)").matcher("C++ (언어): 설명").find());
        assertFalse(ReminderPattern.definition("^{K}$").withKey("a.c").matcher("abc").find());
        for (String bad : List.of("\\w+", "\\bkey", "(?P<name>a)", "(a)\\1", "[\\S]", "{K}?")) {
            assertThrows(IllegalArgumentException.class, () -> ReminderPattern.definition(bad), bad);
        }
        ObjectNode config = production();
        ((ObjectNode) config.path("sentence")).set("skip_patterns", MAPPER.readTree("[\"\\\\w\"]"));
        assertThrows(IllegalArgumentException.class, () -> parse(config));
    }
}
