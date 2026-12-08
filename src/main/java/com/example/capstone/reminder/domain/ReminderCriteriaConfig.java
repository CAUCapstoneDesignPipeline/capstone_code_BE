package com.example.capstone.reminder.domain;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 전에 배운 내용 알림의 기준 값(src/main/resources/reminder/criteria.json). 모양은 AI experiments/reminder/configs/*.json과 같고,
 * 빠진 값은 criteria.py의 DEFAULTS로 채우며 모르는 이름은 거절한다(criteria.resolve_config).
 * <p>
 * 서버는 운영 기준(configs/production.json)이 켠 경로만 옮겼다. 그래서 옮기지 않은 경로를 켜는 값이 들어오면(예: explained.title이 off가 아님,
 * sentence.mode가 definition_only가 아님, score.min이 0이 아님) 조용히 무시하지 않고 읽을 때 실패한다. 켜진 경로의 문턱(시점 창, 흔한 키워드,
 * 글자 수, 정의 꼴·제외 정규식, 다른 뜻 문턱, 제목 가중치, 개수)과 지금 노트에서의 비중 순서(rank.current)는 이 파일만 바꿔 조정할 수 있다.
 * <p>
 * timing.source는 서버가 노트의 시점(when)을 무엇으로 채우는지다: {@link #TERM}은 최상위 주제의 수강 학기 순번, {@link #CREATED}는 노트 작성 시각(epoch 초).
 * 실험의 기본값 when(기록에 적힌 값)은 서버가 채울 값을 정하지 않으므로 받지 않는다.
 */
public record ReminderCriteriaConfig(
        String name,
        int maxMarks,
        long window,
        String timingSource,
        int minHub,
        double hubRatio,
        Integer maxTopics,
        int minChars,
        int hangulSingleMinChars,
        boolean skipHeadings,
        List<ReminderPattern> skipPatterns,
        List<ReminderPattern> definitionPatterns,
        double scoreMin,
        double titleWeight,
        int maxDf,
        double minTopicOverlap,
        double minKeyContext,
        List<String> rankCurrent,
        SenseDecision senseDecision) {

    /**
     * sense.decision(다른 뜻 판정, docs #77): 판정을 쓸지와 저장된 판정을 쓸 수 있는 질문 판, 두 확률의 문턱.
     * enabled가 false면 판정과 관련된 어떤 동작도 일어나지 않는다. 읽은 값을 쓰는 코드는 판정 흐름을 구현하는 변경에서 더한다.
     */
    public record SenseDecision(boolean enabled, String promptVersion, double minSense, double minExplains) {
    }

    /** timing.source: 최상위 주제의 수강 학기 순번. */
    public static final String TERM = "term";
    /** timing.source: 노트 작성 시각(epoch 초). */
    public static final String CREATED = "created";
    /** rank.current에 쓸 수 있는 이름(criteria.RANK_CURRENT). */
    public static final List<String> RANK_CURRENT = List.of("title", "heading", "bold", "mentions", "title_or_heading");

    /** criteria.DEFAULTS. */
    private static final String DEFAULTS = """
            {"name": "", "description": "", "max_marks": 5,
             "timing": {"window": 0, "source": "when"},
             "common": {"min_hub": 5, "hub_ratio": 0.15, "max_topics": null},
             "shape": {"min_chars": 2, "single_token_min_chars": 0, "ascii_min_chars": 0, "hangul_single_min_chars": 0, "deny": []},
             "explained": {"title": "token", "heading_max_level": 0, "mention_top_k": 0, "min_mentions": 0, "definition": false},
             "sentence": {"mode": "first", "skip_headings": false, "min_chars": 0, "skip_patterns": [],
                          "definition_patterns": ["{K}\\\\s*(은|는|이란|란)\\\\s", "{K}\\\\s*[:：]"]},
             "score": {"min": 0, "cap": 5, "weights": {"title": 0.0, "heading": 0.0, "definition": 0.0, "mentions": 0.0, "bold": 0.0}},
             "sense": {"max_df": 15, "min_shared": 0, "min_topic_overlap": 0.0, "min_key_context": 0.0,
                       "decision": {"enabled": false, "prompt_version": "reminder-sense-1", "min_sense": 0.9, "min_explains": 0.9}},
             "rank": {"current": []}}
            """;

    public ReminderCriteriaConfig {
        skipPatterns = List.copyOf(skipPatterns);
        definitionPatterns = List.copyOf(definitionPatterns);
        rankCurrent = List.copyOf(rankCurrent);
    }

    /** 다른 뜻 문턱이 하나라도 켜졌는가(criteria.marks의 sense_on). min_shared는 옮기지 않았으므로 늘 0이다. */
    public boolean senseOn() {
        return minTopicOverlap > 0 || minKeyContext > 0;
    }

    /** 설정 JSON을 읽는다. 틀렸거나 옮기지 않은 경로를 켜면 IllegalArgumentException이다. */
    public static ReminderCriteriaConfig parse(JsonNode config, ObjectMapper mapper) {
        if (config == null || !config.isObject()) {
            throw new IllegalArgumentException("기준 설정은 JSON 객체다");
        }
        JsonNode c = merge(mapper.readTree(DEFAULTS), config, "");
        if (!c.path("description").isString() || !c.path("name").isString()) {
            throw new IllegalArgumentException("name·description은 문자열이다");
        }
        // criteria.resolve_config의 검사
        String title = text(c, "explained", "title");
        if (!List.of("off", "equals", "token", "substring").contains(title)) {
            throw new IllegalArgumentException("explained.title은 off, equals, token, substring 중 하나다");
        }
        String mode = text(c, "sentence", "mode");
        if (!List.of("first", "definition_first", "definition_only").contains(mode)) {
            throw new IllegalArgumentException("sentence.mode는 first, definition_first, definition_only 중 하나다");
        }
        if (number(c, "score", "cap") <= 0) {
            throw new IllegalArgumentException("score.cap은 양수다");
        }
        int maxDf = integer(c, "sense", "max_df");
        if (maxDf < 1) {
            throw new IllegalArgumentException("sense.max_df는 1 이상이다");
        }
        // 값이 켜진 길을 쓰는 코드는 아직 없다. 모양만 검사한다(criteria.resolve_config)
        String promptVersion = text(c, "sense", "decision", "prompt_version");
        if (promptVersion.isEmpty()) {
            throw new IllegalArgumentException("sense.decision.prompt_version은 빈 글이 아니다");
        }
        double minSense = number(c, "sense", "decision", "min_sense");
        double minExplains = number(c, "sense", "decision", "min_explains");
        if (!(minSense >= 0 && minSense <= 1) || !(minExplains >= 0 && minExplains <= 1)) {
            throw new IllegalArgumentException("sense.decision.min_sense, min_explains는 0 이상 1 이하 수다");
        }
        SenseDecision senseDecision = new SenseDecision(bool(c, "sense", "decision", "enabled"), promptVersion, minSense, minExplains);
        String source = text(c, "timing", "source");
        if (!List.of("when", TERM, CREATED).contains(source)) {
            throw new IllegalArgumentException("timing.source는 when, term, created 중 하나다");
        }
        List<String> rank = strings(c, "rank", "current");
        if (!RANK_CURRENT.containsAll(rank) || new HashSet<>(rank).size() != rank.size()) {
            throw new IllegalArgumentException("rank.current는 " + RANK_CURRENT + "에서 겹치지 않게 고른 목록이다");
        }
        // 서버가 옮긴 경로만 쓴다
        off(title.equals("off"), "explained.title은 off만 쓸 수 있다");
        off(integer(c, "explained", "heading_max_level") == 0, "explained.heading_max_level은 0만 쓸 수 있다");
        off(integer(c, "explained", "mention_top_k") == 0, "explained.mention_top_k는 0만 쓸 수 있다");
        off(integer(c, "explained", "min_mentions") == 0, "explained.min_mentions는 0만 쓸 수 있다");
        off(bool(c, "explained", "definition"), "explained.definition은 true만 쓸 수 있다");
        off(mode.equals("definition_only"), "sentence.mode는 definition_only만 쓸 수 있다");
        off(integer(c, "sentence", "min_chars") == 0, "sentence.min_chars는 0만 쓸 수 있다");
        off(integer(c, "shape", "single_token_min_chars") == 0, "shape.single_token_min_chars는 0만 쓸 수 있다");
        off(integer(c, "shape", "ascii_min_chars") == 0, "shape.ascii_min_chars는 0만 쓸 수 있다");
        off(strings(c, "shape", "deny").isEmpty(), "shape.deny는 빈 목록만 쓸 수 있다");
        off(number(c, "score", "min") == 0, "score.min은 0만 쓸 수 있다");
        for (String weight : List.of("heading", "definition", "mentions", "bold")) {
            off(c.path("score").path("weights").path(weight).isNumber() && c.path("score").path("weights").path(weight).asDouble() == 0,
                    "score.weights." + weight + "는 0만 쓸 수 있다");
        }
        off(integer(c, "sense", "min_shared") == 0, "sense.min_shared는 0만 쓸 수 있다");
        off(!source.equals("when"), "timing.source는 term이나 created만 쓸 수 있다");

        JsonNode maxTopics = c.path("common").path("max_topics");
        if (!maxTopics.isNull() && !(maxTopics.isIntegralNumber() && maxTopics.canConvertToInt())) {
            throw new IllegalArgumentException("common.max_topics는 정수나 null이다");
        }
        int maxMarks = integer(c, "max_marks");
        long window = integer(c, "timing", "window");
        int minChars = integer(c, "shape", "min_chars");
        int hangul = integer(c, "shape", "hangul_single_min_chars");
        double hubRatio = number(c, "common", "hub_ratio");
        if (maxMarks < 0 || window < 0 || hangul < 0 || hubRatio < 0) {
            throw new IllegalArgumentException("max_marks, timing.window, shape.hangul_single_min_chars, common.hub_ratio는 음수가 아니다");
        }
        return new ReminderCriteriaConfig(
                c.path("name").asString(),
                maxMarks,
                window,
                source,
                integer(c, "common", "min_hub"),
                hubRatio,
                maxTopics.isNull() ? null : maxTopics.asInt(),
                minChars,
                hangul,
                bool(c, "sentence", "skip_headings"),
                strings(c, "sentence", "skip_patterns").stream().map(ReminderPattern::plain).toList(),
                strings(c, "sentence", "definition_patterns").stream().map(ReminderPattern::definition).toList(),
                number(c, "score", "min"),
                number(c, "score", "weights", "title"),
                maxDf,
                number(c, "sense", "min_topic_overlap"),
                number(c, "sense", "min_key_context"),
                rank,
                senseDecision);
    }

    /** 기본값 위에 설정을 얹는다. 모르는 이름은 오타일 수 있어 거절한다. */
    private static JsonNode merge(JsonNode base, JsonNode over, String path) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        Map<String, JsonNode> values = new LinkedHashMap<>();
        base.properties().forEach(e -> values.put(e.getKey(), e.getValue()));
        for (Iterator<Map.Entry<String, JsonNode>> it = over.properties().iterator(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode b = base.get(e.getKey());
            if (b == null) {
                throw new IllegalArgumentException("설정에 모르는 이름이 있다: " + path + e.getKey());
            }
            values.put(e.getKey(), b.isObject() && e.getValue().isObject() ? merge(b, e.getValue(), path + e.getKey() + ".") : e.getValue());
        }
        values.forEach(out::set);
        return out;
    }

    private static void off(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException("서버가 옮기지 않은 기준 경로다: " + message);
        }
    }

    private static JsonNode at(JsonNode c, String... path) {
        JsonNode node = c;
        for (String p : path) {
            node = node.path(p);
        }
        return node;
    }

    private static int integer(JsonNode c, String... path) {
        JsonNode node = at(c, path);
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new IllegalArgumentException(String.join(".", path) + "는 정수다");
        }
        return node.asInt();
    }

    private static double number(JsonNode c, String... path) {
        JsonNode node = at(c, path);
        if (!node.isNumber()) {
            throw new IllegalArgumentException(String.join(".", path) + "는 수다");
        }
        return node.asDouble();
    }

    private static boolean bool(JsonNode c, String... path) {
        JsonNode node = at(c, path);
        if (!node.isBoolean()) {
            throw new IllegalArgumentException(String.join(".", path) + "는 true나 false다");
        }
        return node.asBoolean();
    }

    private static String text(JsonNode c, String... path) {
        JsonNode node = at(c, path);
        if (!node.isString()) {
            throw new IllegalArgumentException(String.join(".", path) + "는 문자열이다");
        }
        return node.asString();
    }

    private static List<String> strings(JsonNode c, String... path) {
        JsonNode node = at(c, path);
        if (!node.isArray()) {
            throw new IllegalArgumentException(String.join(".", path) + "는 문자열 목록이다");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isString()) {
                throw new IllegalArgumentException(String.join(".", path) + "는 문자열 목록이다");
            }
            out.add(item.asString());
        }
        return out;
    }
}
