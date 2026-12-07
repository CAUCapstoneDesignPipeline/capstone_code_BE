package com.example.capstone.reminder.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 전에 배운 내용 알림: 노트 하나에서 표시할 키워드를 고르는 기준. AI experiments/reminder/criteria.py의 marks()를 운영 설정
 * (configs/production.json = src/main/resources/reminder/criteria.json)이 켠 경로만 옮긴 것이고, 같은 입력에 같은 표시를 같은 순서로 낸다.
 * 이 클래스는 DB·파일을 읽지 않는다.
 *
 * <h2>입력의 모양 (criteria.py의 note와 같다)</h2>
 * {@link Note}: id, topic(최상위 주제 id 문자열, 미분류는 null), when(시점, 없으면 null), title, body,
 * concepts(label, key, mentions[start, end, surface]). 위치는 본문의 UTF-16 단위다. 한 노트 안에서 key는 겹치지 않는다.
 * when은 이 클래스가 값의 뜻을 모르고 크기만 견준다. 서버는 기준 설정의 timing.source에 따라 최상위 주제의 수강 학기 순번({@link #termOrdinal})이나
 * 노트 작성 시각(epoch 초)으로 채운다.
 * liveBody는 서버만 쓰는 값으로, null이 아니면 예전 노트의 문장이 이 글에 글자 그대로 있을 때만 그 노트를 쓴다(실험과 대조할 때는 null).
 * <p>
 * 실험과 대조할 때는 {@link #marks(Note, List, Set)}에 노트 전체를 준다. 서버는 세는 데 쓰는 키 목록({@link Keys})만 모든 노트에서 읽어
 * {@link Corpus}를 만들고, {@link #sources}가 고른 노트만 본문까지 읽어 {@link #marks(Note, Corpus, Map, Set)}에 준다. 두 길의 결과는 같다.
 *
 * <h2>기준 (criteria.py 모듈 설명의 번호)</h2>
 * <ol>
 * <li>색인: df[key]는 key를 가진 노트 수, topics[key]는 key가 나오는 서로 다른 주제 수(미분류 제외).</li>
 * <li>예전 노트 후보: 주제가 다르고(미분류끼리는 견주지 않는다) 같은 key가 있고 시점이 맞다. O가 N보다 window 넘게 앞서면 earlier,
 * 차이가 window 이내면 unknown, O가 나중이면 뺀다. when이 하나라도 없으면 unknown(criteria.timing_of).</li>
 * <li>흔한 키워드: df &gt; max(min_hub, floor(노트 수 × hub_ratio)) 이거나 topics &gt; max_topics. 모양: 코드 포인트 수 &lt; min_chars,
 * 공백 없는 한글 낱말이 hangul_single_min_chars 미만.</li>
 * <li>다른 뜻(3a): df ≤ max_df인 key만 세어 주제 겹침 &lt; min_topic_overlap(한쪽이 미분류거나 비면 보지 않는다),
 * 같이 나오는 key의 겹침 &lt; min_key_context이면 뺀다.</li>
 * <li>설명한 노트와 문장(4·5, definition_only): key의 언급이 든 문장 가운데 제목줄(skip_headings)과 skip_patterns에 걸린 문장을 빼고
 * 정의 꼴(definition_patterns)인 첫 문장. 없으면 그 노트는 후보가 아니다.</li>
 * <li>점수: weights.title × (정규화한 제목에 key가 낱말로 있음), 소수 여섯째 자리 반올림. score.min 미만은 뺀다.</li>
 * <li>key마다 예전 노트 하나: 점수 내림차순, 언급 수 내림차순, when 오름차순(없음은 뒤), id 오름차순.</li>
 * <li>그만 보기한 key를 빼고 점수 내림차순, 예전 노트 언급 수 내림차순, key 오름차순으로 max_marks개. rank.current가 비어 있지 않으면
 * 이 정렬 키 앞에 목록의 순서대로 지금 노트에서의 비중을 둔다(모두 내림차순, criteria.current_view·rank_prefix): title은 지금 노트의 정규화한
 * 제목에 key가 낱말로 있음, heading은 지금 노트의 언급 가운데 # 제목줄 문장 안에 있는 것이 있음, bold는 언급 가운데 굵은 글씨 구간 안에 완전히
 * 들어 있는 것이 있음, mentions는 지금 노트의 언급 수, title_or_heading은 title 또는 heading.</li>
 * </ol>
 * 문자열 순서는 파이썬처럼 코드 포인트 순이다.
 * <p>
 * 정규식(정의 꼴·제외 패턴)은 한 번의 {@link #marks(Note, Corpus, Map, Set)}에서 모두 합쳐 {@link #REGEX_LIMIT} 안에 끝나야 한다. 넘으면
 * {@link RegexTimeoutException}이다. 공백이 수만 자 이어진 문장처럼 되돌아가기가 커지는 입력에서 요청 하나가 스레드를 오래 잡지 않게 하는 상한이고,
 * 보통의 노트는 이 시간의 천분의 일도 쓰지 않는다.
 */
public final class ReminderCriteria {
    public static final String EARLIER = "earlier";
    public static final String UNKNOWN = "unknown";

    /** 한 번의 표시 계산에서 정규식에 쓸 수 있는 시간. */
    public static final Duration REGEX_LIMIT = Duration.ofSeconds(1);

    private static final Comparator<String> PYTHON_ORDER = ReminderText::compare;

    private final ReminderCriteriaConfig config;

    public ReminderCriteria(ReminderCriteriaConfig config) {
        this.config = Objects.requireNonNull(config);
    }

    public ReminderCriteriaConfig config() {
        return config;
    }

    /** 본문 언급 하나. start·end는 UTF-16 위치(end 미포함), surface는 그 자리의 글자다. */
    public record Mention(int start, int end, String surface) {
    }

    /** 노트의 키워드. key는 label을 정규화한 것({@link ReminderKeyword#normalize}). */
    public record Concept(String label, String key, List<Mention> mentions) {
        public Concept {
            mentions = List.copyOf(mentions);
        }
    }

    /** 노트 기록. 모양은 클래스 설명을 본다. */
    public record Note(String id, String topic, Long when, String title, String body, List<Concept> concepts, String liveBody) {
        public Note {
            concepts = List.copyOf(concepts);
            Set<String> seen = new HashSet<>();
            for (Concept concept : concepts) {
                if (!seen.add(concept.key())) {
                    throw new IllegalArgumentException("노트 " + id + "에 같은 key가 둘이다: " + concept.key());
                }
            }
        }

        public Keys keys() {
            return new Keys(id, topic, when, concepts.stream().map(Concept::key).toList());
        }
    }

    /** 세는 데 쓰는 노트 요약: 노트의 key 목록. */
    public record Keys(String id, String topic, Long when, List<String> keys) {
        public Keys {
            keys = List.copyOf(new LinkedHashSet<>(keys));
        }
    }

    /** 예전 노트와 그 문장. start·end는 예전 노트 본문의 UTF-16 위치, text는 그 문장 글자 그대로다. */
    public record Source(String noteId, int start, int end, String text) {
    }

    /**
     * 표시 하나. current는 지금 노트에서 그 key의 맨 앞 언급, timing은 earlier·unknown, score와 mentions(예전 노트의 언급 수)는 순서를 정한 값이다.
     */
    public record Mark(String key, String label, String timing, Mention current, Source source, double score, int mentions) {
    }

    /** 실험과 같은 입력: 모든 노트를 본문까지 준다. note는 notes 가운데 하나여야 한다. */
    public List<Mark> marks(Note note, List<Note> notes, Set<String> dismissed) {
        Map<String, Note> details = new LinkedHashMap<>();
        for (Note n : notes) {
            details.put(n.id(), n);
        }
        Corpus corpus = new Corpus(notes.stream().map(Note::keys).toList());
        return marks(note, corpus, details, dismissed);
    }

    /** 본문까지 읽어야 하는 노트 id: 표시할 수 있는 key마다 주제·시점·다른 뜻 조건을 지나는 예전 노트. 지금 노트는 넣지 않는다. */
    public Set<String> sources(String noteId, Corpus corpus, Set<String> dismissed) {
        Keys current = corpus.require(noteId);
        Set<String> currentKeys = senseKeys(current.keys(), corpus);
        Set<String> out = new TreeSet<>(PYTHON_ORDER);
        for (String key : current.keys()) {
            if (passesKey(key, corpus, dismissed)) {
                eligible(current.topic(), current.when(), currentKeys, key, corpus, true).forEach(c -> out.add(c.id()));
            }
        }
        return out;
    }

    /**
     * 지금 노트 note에 붙일 표시. corpus는 note를 포함한 모든 노트의 key 목록이고, details에는 {@link #sources}가 고른 노트가 본문까지 있어야 한다.
     */
    public List<Mark> marks(Note note, Corpus corpus, Map<String, Note> details, Set<String> dismissed) {
        corpus.require(note.id());
        Budget budget = new Budget(System.nanoTime() + REGEX_LIMIT.toNanos());
        Set<String> currentKeys = senseKeys(note.concepts().stream().map(Concept::key).toList(), corpus);
        Map<String, List<Pattern>> definitions = new HashMap<>();
        Map<String, Index> indexes = new HashMap<>();
        List<Ranked> found = new ArrayList<>();
        Current current = null;
        for (Concept concept : note.concepts()) {
            String key = concept.key();
            if (!passesKey(key, corpus, dismissed)) {
                continue;
            }
            Best best = best(note, key, currentKeys, true, corpus, details, indexes, definitions, budget);
            if (best == null || concept.mentions().isEmpty()) {
                continue;
            }
            Mention first = concept.mentions().stream().sorted(MENTION_ORDER).findFirst().orElseThrow();
            int[] prefix = NO_PREFIX;
            if (!config.rankCurrent().isEmpty()) {
                if (current == null) {
                    current = new Current(note);
                }
                prefix = rankPrefix(current.view(concept));
            }
            found.add(new Ranked(prefix, new Mark(key, concept.label(), best.timing(), first, best.source(), best.score(), best.mentions())));
        }
        found.sort(RANKED_ORDER);
        return found.subList(0, Math.min(found.size(), config.maxMarks())).stream().map(Ranked::mark).toList();
    }

    /**
     * key 하나의 가장 좋은 예전 노트(criteria.pick_best). applySense면 다른 뜻 문턱(6번 기준)으로 거르고, 아니면 거르지 않는다(판정 쌍).
     * 설명한 노트·문장·점수·지금 본문에 문장이 남아 있는지는 두 경우 모두 본다. 없으면 null.
     */
    private Best best(Note note, String key, Set<String> currentKeys, boolean applySense, Corpus corpus, Map<String, Note> details,
            Map<String, Index> indexes, Map<String, List<Pattern>> definitions, Budget budget) {
        Best best = null;
        for (Candidate candidate : eligible(note.topic(), note.when(), currentKeys, key, corpus, applySense)) {
            Note source = details.get(candidate.id());
            if (source == null) {
                throw new IllegalArgumentException("본문을 읽지 않은 예전 노트다: " + candidate.id());
            }
            Concept sourceConcept = source.concepts().stream().filter(c -> c.key().equals(key)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("노트 " + source.id() + "의 key 목록과 개념이 다르다: " + key));
            Index index = indexes.computeIfAbsent(source.id(), id -> new Index(source.body()));
            List<Pattern> patterns = definitions.computeIfAbsent(key, this::definitionPatterns);
            Integer sentence = definitionSentence(index, sourceConcept, patterns, budget);
            if (sentence == null) {
                continue;   // 설명한 노트가 아니다(정의 꼴 문장 없음)
            }
            ReminderText.Sentence s = index.sentences.get(sentence);
            String text = source.body().substring(s.start(), s.end());
            if (source.liveBody() != null && !source.liveBody().contains(text)) {
                continue;   // 서버만: 그 문장이 지금 본문에 없다
            }
            double score = score(key, source.title());
            if (score < config.scoreMin()) {
                continue;
            }
            Best next = new Best(score, sourceConcept.mentions().size(), source.when(), source.id(), candidate.timing(),
                    new Source(source.id(), s.start(), s.end(), text));
            if (best == null || next.compareTo(best) < 0) {
                best = next;
            }
        }
        return best;
    }

    /** 표시의 순서(criteria.marks의 정렬): 지금 노트에서의 비중, 점수 내림차순, 예전 노트 언급 수 내림차순, key 오름차순. */
    private static final Comparator<Ranked> RANKED_ORDER = Comparator.<Ranked, int[]>comparing(Ranked::prefix, Arrays::compare)
            .thenComparing(r -> r.mark().score(), ReminderCriteria::descending)
            .thenComparing(r -> r.mark().mentions(), Comparator.reverseOrder())
            .thenComparing(r -> r.mark().key(), PYTHON_ORDER);

    // ---------------------------------------------------------------- 다른 뜻 판정 쌍 (docs #77)

    /**
     * 다른 뜻 판정 쌍 하나(api/rules.md "켜져 있을 때의 계산 차례"의 2, criteria.py marks(..., decisions=)의 판정을 물은 쌍).
     * 지금 노트의 key에 6번 기준(다른 뜻 문턱)을 따지지 않고 고른 가장 좋은 예전 노트다. current는 지금 노트에서 그 key의 맨 앞 언급,
     * currentSentence는 그 언급이 든 문장(어느 문장에도 들지 않으면 언급 자리의 글자), source는 예전 노트와 정의 꼴 문장(조회의 source.quote)이다.
     * 두 문장은 노트 본문의 글자 그대로이고 AI에 보내거나 해시를 낼 때는 {@link ReminderSense#fit}으로 맞춘다.
     * timing·score·mentions는 표시의 순서를 정한 값으로, 판정이 통과시키면 이 쌍이 그대로 표시가 된다.
     */
    public record SensePair(String key, String label, Mention current, String currentSentence, String timing, Source source, double score, int mentions) {
        /** 맞춘 두 문장의 해시({@link ReminderSense#hash}). 판정을 저장하고 찾는 키의 한 부분이다. */
        public String sentenceSha256() {
            return ReminderSense.hash(currentSentence, source.text());
        }

        /** 이 쌍이 판정을 통과시킨 표시. */
        public Mark mark() {
            return new Mark(key, label, timing, current, source, score, mentions);
        }
    }

    /**
     * 본문까지 읽어야 하는 노트 id(판정 쌍): 표시할 수 있는 key마다 주제·시점 조건을 지나는 예전 노트(6번 기준은 따지지 않는다).
     * {@link #sources}가 고른 노트를 모두 담는다. 지금 노트는 넣지 않는다.
     */
    public Set<String> senseSources(String noteId, Corpus corpus, Set<String> dismissed) {
        Keys current = corpus.require(noteId);
        Set<String> out = new TreeSet<>(PYTHON_ORDER);
        for (String key : current.keys()) {
            if (passesKey(key, corpus, dismissed)) {
                eligible(current.topic(), current.when(), Set.of(), key, corpus, false).forEach(c -> out.add(c.id()));
            }
        }
        return out;
    }

    /**
     * 지금 노트 note의 판정 쌍(api/rules.md "켜져 있을 때의 계산 차례"의 1·2): 그만 보기·모양·흔한 키워드(3·4·7번)를 지나는 key마다,
     * 1·2·5번 기준을 만족한 예전 노트 가운데 "예전 노트와 문장"의 순서로 가장 앞선 하나. 그런 노트가 없거나 지금 노트에 언급이 없는 key는 쌍이 없다.
     * 결과는 조회가 표시를 늘어놓는 순서다(예전 노트 쪽 항목은 쌍의 예전 노트로 본다). 상한(max_marks)으로 자르지 않는다.
     * corpus·details는 {@link #marks(Note, Corpus, Map, Set)}와 같고 details에는 {@link #senseSources}가 고른 노트가 본문까지 있어야 한다.
     * 정규식은 이 호출 하나에서 {@link #REGEX_LIMIT} 안에 끝나야 한다(넘으면 {@link RegexTimeoutException}).
     */
    public List<SensePair> sensePairs(Note note, Corpus corpus, Map<String, Note> details, Set<String> dismissed) {
        corpus.require(note.id());
        Budget budget = new Budget(System.nanoTime() + REGEX_LIMIT.toNanos());
        Map<String, List<Pattern>> definitions = new HashMap<>();
        Map<String, Index> indexes = new HashMap<>();
        Current current = new Current(note);
        List<Ranked> found = new ArrayList<>();
        Map<String, SensePair> pairs = new HashMap<>();   // key마다 하나
        for (Concept concept : note.concepts()) {
            String key = concept.key();
            if (!passesKey(key, corpus, dismissed)) {
                continue;
            }
            Best best = best(note, key, Set.of(), false, corpus, details, indexes, definitions, budget);
            if (best == null || concept.mentions().isEmpty()) {
                continue;
            }
            Mention first = concept.mentions().stream().sorted(MENTION_ORDER).findFirst().orElseThrow();
            int[] prefix = config.rankCurrent().isEmpty() ? NO_PREFIX : rankPrefix(current.view(concept));
            SensePair pair = new SensePair(key, concept.label(), first, current.sentence(first), best.timing(), best.source(), best.score(), best.mentions());
            pairs.put(key, pair);
            found.add(new Ranked(prefix, pair.mark()));
        }
        found.sort(RANKED_ORDER);
        return found.stream().map(r -> pairs.get(r.mark().key())).toList();
    }

    /**
     * 저장된 판정을 쓰는 표시(api/rules.md "전에 배운 내용 알림"의 계산 차례, criteria.py marks(..., decisions=)의 3b 경로).
     * 판정 사용 설정이 꺼져 있거나 stored가 비어 있으면 {@link #marks(Note, Corpus, Map, Set)}와 같다(판정 경로가 없다).
     * 켜져 있으면 key마다 먼저 6번 기준 없이 고른 가장 좋은 예전 노트(판정 쌍)를 구해, 그 쌍에 쓸 수 있는 판정({@link ReminderSense#usable})이 있으면
     * 그 key는 판정만으로 정한다: 두 확률이 문턱 이상이면 그 쌍이 후보이고 아니면 그 key는 표시하지 않는다(다른 예전 노트로 넘어가지 않는다).
     * 쓸 수 있는 판정이 없으면 그 key는 6번 기준을 적용한 지금의 계산 그대로다. 정렬과 상한은 {@link #marks(Note, Corpus, Map, Set)}와 같다.
     * stored는 이 사용자·이 노트의 판정만 담는다({@link ReminderSense#byPair}). details에는 {@link #senseSources}가 고른 노트가 본문까지 있어야 한다.
     * 정규식은 이 호출 하나에서 {@link #REGEX_LIMIT} 안에 끝나야 한다(넘으면 {@link RegexTimeoutException}).
     */
    public List<Mark> marks(Note note, Corpus corpus, Map<String, Note> details, Set<String> dismissed, Map<List<String>, ReminderSense.Decision> stored) {
        ReminderCriteriaConfig.SenseDecision setting = config.senseDecision();
        if (!setting.enabled() || stored.isEmpty()) {
            return marks(note, corpus, details, dismissed);
        }
        corpus.require(note.id());
        Budget budget = new Budget(System.nanoTime() + REGEX_LIMIT.toNanos());
        Set<String> currentKeys = senseKeys(note.concepts().stream().map(Concept::key).toList(), corpus);
        Map<String, List<Pattern>> definitions = new HashMap<>();
        Map<String, Index> indexes = new HashMap<>();
        Current current = new Current(note);
        List<Ranked> found = new ArrayList<>();
        for (Concept concept : note.concepts()) {
            String key = concept.key();
            if (!passesKey(key, corpus, dismissed) || concept.mentions().isEmpty()) {
                continue;
            }
            Best best = best(note, key, Set.of(), false, corpus, details, indexes, definitions, budget);   // 판정을 물은 쌍
            if (best == null) {
                continue;   // 6번 기준을 더해도 예전 노트가 생기지 않는다
            }
            Mention first = concept.mentions().stream().sorted(MENTION_ORDER).findFirst().orElseThrow();
            SensePair pair = new SensePair(key, concept.label(), first, current.sentence(first), best.timing(), best.source(), best.score(), best.mentions());
            ReminderSense.Decision decision = ReminderSense.usable(pair, stored, setting.promptVersion());
            Mark mark;
            if (decision == null) {
                Best now = best(note, key, currentKeys, true, corpus, details, indexes, definitions, budget);   // 쓸 수 있는 판정이 없다: 지금의 계산
                if (now == null) {
                    continue;
                }
                mark = new Mark(key, concept.label(), now.timing(), first, now.source(), now.score(), now.mentions());
            } else if (ReminderSense.passes(decision, setting)) {
                mark = pair.mark();
            } else {
                continue;   // 판정이 거른 key는 다른 예전 노트로 넘어가지 않는다
            }
            int[] prefix = config.rankCurrent().isEmpty() ? NO_PREFIX : rankPrefix(current.view(concept));
            found.add(new Ranked(prefix, mark));
        }
        found.sort(RANKED_ORDER);
        return found.subList(0, Math.min(found.size(), config.maxMarks())).stream().map(Ranked::mark).toList();
    }

    /** 수강 학기의 순번: termYear × 4 + (first 0, summer 1, second 2, winter 3). 둘 중 하나라도 없으면 null(학기를 적지 않은 주제). */
    public static Long termOrdinal(Integer termYear, String term) {
        if (termYear == null || term == null) {
            return null;
        }
        int index = TERMS.indexOf(term);
        if (index < 0) {
            throw new IllegalArgumentException("모르는 학기다: " + term);
        }
        return termYear * 4L + index;
    }

    private static final List<String> TERMS = List.of("first", "summer", "second", "winter");
    private static final int[] NO_PREFIX = new int[0];

    /** 정렬 전의 표시와 그 앞에 둘 지금 노트에서의 비중(부호를 바꿔 작을수록 앞). */
    private record Ranked(int[] prefix, Mark mark) {
    }

    /** criteria.current_view: 지금 노트에서 key의 비중. */
    record CurrentView(boolean title, boolean heading, boolean bold, int mentions) {
    }

    /** criteria.rank_prefix: rank.current의 이름마다 값의 부호를 바꿔(내림차순) 늘어놓는다. */
    private int[] rankPrefix(CurrentView view) {
        List<String> names = config.rankCurrent();
        int[] out = new int[names.size()];
        for (int i = 0; i < out.length; i++) {
            int value = switch (names.get(i)) {
                case "title" -> view.title() ? 1 : 0;
                case "heading" -> view.heading() ? 1 : 0;
                case "bold" -> view.bold() ? 1 : 0;
                case "mentions" -> view.mentions();
                case "title_or_heading" -> view.title() || view.heading() ? 1 : 0;
                default -> throw new IllegalStateException("rank.current의 모르는 이름이다: " + names.get(i));
            };
            out[i] = -value;
        }
        return out;
    }

    /** 지금 노트의 문장과 굵은 글씨 구간. 지금 노트에서의 비중을 처음 볼 때 한 번 만든다. */
    private static final class Current {
        private final Note note;
        private final String title;
        private final Index index;
        private final List<ReminderText.Span> bold;

        Current(Note note) {
            this.note = note;
            this.title = ReminderKeyword.normalize(note.title());
            this.index = new Index(note.body());
            this.bold = ReminderText.boldSpans(note.body());
        }

        /**
         * 언급 하나가 든 문장(criteria._current_sentence). 어느 문장에도 들지 않으면 언급 자리의 글자이고, 위치가 본문을 벗어나면 언급의 글자(surface)다.
         * 위치는 파이썬 글자 경계로 맞춘다.
         */
        String sentence(Mention mention) {
            String body = note.body();
            int start = ReminderText.boundary(body, mention.start());
            Integer si = index.sentenceAt(start);
            if (si != null) {
                ReminderText.Sentence s = index.sentences.get(si);
                return body.substring(s.start(), s.end());
            }
            int end = ReminderText.boundary(body, mention.end());
            if (start < 0 || end > body.length() || start > end) {
                return mention.surface();
            }
            return body.substring(start, end);
        }

        /** 제목은 token 방식, 제목줄과 굵은 글씨는 언급의 시작이 든 문장과 언급 전체가 든 구간으로 본다(파이썬 글자 경계에 맞춘다). */
        CurrentView view(Concept concept) {
            boolean heading = false;
            boolean inBold = false;
            for (Mention mention : concept.mentions()) {
                int start = ReminderText.boundary(note.body(), mention.start());
                int end = ReminderText.boundary(note.body(), mention.end());
                Integer si = index.sentenceAt(start);
                heading |= si != null && index.sentences.get(si).level() > 0;
                for (ReminderText.Span span : bold) {
                    if (span.start() <= start && end <= span.end()) {
                        inBold = true;
                        break;
                    }
                }
            }
            return new CurrentView(ReminderText.titleHasToken(concept.key(), title), heading, inBold, concept.mentions().size());
        }
    }

    // ---------------------------------------------------------------- key 하나

    /** 그만 보기, 모양, 흔한 키워드. */
    private boolean passesKey(String key, Corpus corpus, Set<String> dismissed) {
        return !dismissed.contains(key) && passesShape(key) && passesCommon(key, corpus);
    }

    /** criteria.shape_reason (min_chars, hangul_single). */
    private boolean passesShape(String key) {
        int n = ReminderText.length(key);
        if (n < config.minChars()) {
            return false;
        }
        return !(config.hangulSingleMinChars() > 0 && !key.contains(" ") && ReminderText.scriptOf(key).equals("hangul")
                && n < config.hangulSingleMinChars());
    }

    /** criteria.common_reason. */
    private boolean passesCommon(String key, Corpus corpus) {
        long hub = Math.max(config.minHub(), (long) Math.floor(corpus.size() * config.hubRatio()));
        if (corpus.df(key) > hub) {
            return false;
        }
        return config.maxTopics() == null || corpus.topicCount(key) <= config.maxTopics();
    }

    /** criteria.timing_of. null이면 O가 나중이라 뺀다. */
    private String timing(Long current, Long source) {
        if (current == null || source == null) {
            return UNKNOWN;
        }
        if (source < current - config.window()) {
            return EARLIER;
        }
        if (Math.abs(source - current) <= config.window()) {
            return UNKNOWN;
        }
        return null;
    }

    private record Candidate(String id, String timing) {
    }

    /** key를 가진 노트(id 순) 가운데 주제·시점·다른 뜻 조건을 지나는 예전 노트. */
    private List<Candidate> eligible(String topic, Long when, Set<String> currentKeys, String key, Corpus corpus, boolean applySense) {
        List<Candidate> out = new ArrayList<>();
        for (String id : corpus.holders(key)) {
            Keys source = corpus.require(id);
            if (Objects.equals(topic, source.topic())) {
                continue;
            }
            String timing = timing(when, source.when());
            if (timing == null) {
                continue;
            }
            if (applySense && config.senseOn()) {
                Double overlap = corpus.topicOverlap(topic, source.topic(), config.maxDf());
                if (overlap != null && overlap < config.minTopicOverlap()) {
                    continue;
                }
                if (keyContext(corpus, key, topic, currentKeys, source) < config.minKeyContext()) {
                    continue;
                }
            }
            out.add(new Candidate(id, timing));
        }
        return out;
    }

    /** 다른 뜻 계산에 쓰는 지금 노트의 key(df ≤ max_df). 문턱이 꺼져 있으면 비어 있다. */
    private Set<String> senseKeys(Collection<String> keys, Corpus corpus) {
        Set<String> out = new HashSet<>();
        if (config.senseOn()) {
            for (String key : keys) {
                if (corpus.df(key) <= config.maxDf()) {
                    out.add(key);
                }
            }
        }
        return out;
    }

    /** criteria.key_context_similarity. */
    private double keyContext(Corpus corpus, String key, String topic, Set<String> currentKeys, Keys source) {
        Set<String> a = new HashSet<>(corpus.keyContext(key, topic, config.maxDf()));
        for (String k : currentKeys) {
            if (!k.equals(key)) {
                a.add(k);
            }
        }
        Set<String> b = new HashSet<>(corpus.keyContext(key, source.topic(), config.maxDf()));
        for (String k : source.keys()) {
            if (!k.equals(key) && corpus.df(k) <= config.maxDf()) {
                b.add(k);
            }
        }
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        return (double) intersection(a, b) / Math.min(a.size(), b.size());
    }

    // ---------------------------------------------------------------- 문장과 점수

    private List<Pattern> definitionPatterns(String key) {
        return config.definitionPatterns().stream().map(p -> p.withKey(key)).toList();
    }

    /** criteria.pick_sentence(definition_only)와 explained_by(definition): 후보 문장 가운데 정의 꼴인 첫 문장 번호. */
    private Integer definitionSentence(Index index, Concept concept, List<Pattern> patterns, Budget budget) {
        for (int si : candidates(index, concept, budget)) {
            ReminderText.Sentence s = index.sentences.get(si);
            CharSequence text = budget.watch(index.body.substring(s.start(), s.end()));
            for (Pattern pattern : patterns) {
                if (pattern.matcher(text).find()) {
                    return si;
                }
            }
        }
        return null;
    }

    /** criteria.sentence_candidates: 언급이 든 문장(앞에서부터, 겹침 없이)에서 제목줄과 skip_patterns에 걸린 문장을 뺀다. */
    private List<Integer> candidates(Index index, Concept concept, Budget budget) {
        Set<Integer> seen = new HashSet<>();
        List<Integer> out = new ArrayList<>();
        for (Mention mention : concept.mentions().stream().sorted(MENTION_ORDER).toList()) {
            Integer si = index.sentenceAt(ReminderText.boundary(index.body, mention.start()));
            if (si == null || !seen.add(si)) {
                continue;
            }
            ReminderText.Sentence s = index.sentences.get(si);
            if (config.skipHeadings() && s.level() > 0) {
                continue;
            }
            CharSequence text = budget.watch(index.body.substring(s.start(), s.end()));
            if (config.skipPatterns().stream().anyMatch(p -> p.find(text))) {
                continue;
            }
            out.add(si);
        }
        return out;
    }

    /** criteria.score_of: 켜진 가중치는 title뿐이다(제목 일치 방식은 token). 소수 여섯째 자리에서 반올림한다(파이썬 round와 같다). */
    private double score(String key, String title) {
        boolean inTitle = ReminderText.titleHasToken(key, ReminderKeyword.normalize(title));
        double total = config.titleWeight() * (inTitle ? 1 : 0) + 0.0;
        return new BigDecimal(total).setScale(6, RoundingMode.HALF_EVEN).doubleValue();
    }

    private static final Comparator<Mention> MENTION_ORDER = Comparator.comparingInt(Mention::start).thenComparingInt(Mention::end);

    /** 내림차순 비교. -0.0과 0.0을 같게 본다(파이썬 비교와 같다). */
    private static int descending(double a, double b) {
        return a > b ? -1 : a < b ? 1 : 0;
    }

    private static int intersection(Set<String> a, Set<String> b) {
        Set<String> small = a.size() <= b.size() ? a : b;
        Set<String> large = small == a ? b : a;
        int n = 0;
        for (String k : small) {
            if (large.contains(k)) {
                n++;
            }
        }
        return n;
    }

    /** key마다 가장 좋은 예전 노트를 고르는 순서(criteria.marks의 order). 작을수록 좋다. */
    private record Best(double score, int mentions, Long when, String id, String timing, Source source) implements Comparable<Best> {
        @Override
        public int compareTo(Best other) {
            int c = descending(score, other.score);
            if (c != 0) {
                return c;
            }
            c = Integer.compare(other.mentions, mentions);
            if (c != 0) {
                return c;
            }
            c = Boolean.compare(when == null, other.when == null);
            if (c != 0) {
                return c;
            }
            c = Long.compare(when == null ? 0 : when, other.when == null ? 0 : other.when);
            if (c != 0) {
                return c;
            }
            return ReminderText.compare(id, other.id);
        }
    }

    /** 정규식이 {@link #REGEX_LIMIT}를 넘겨 표시 계산을 멈췄다. */
    public static final class RegexTimeoutException extends RuntimeException {
        RegexTimeoutException() {
            super("전에 배운 내용 알림의 정규식이 " + REGEX_LIMIT.toMillis() + "ms를 넘었다");
        }
    }

    /** 한 번의 표시 계산이 정규식에 쓸 수 있는 남은 시간. */
    private static final class Budget {
        private final long deadline;
        private int reads;

        Budget(long deadline) {
            this.deadline = deadline;
        }

        CharSequence watch(String text) {
            return new Watched(text, this);
        }

        /** 정규식이 글자를 4096번 읽을 때마다 시계를 본다. */
        void read() {
            if ((++reads & 0xFFF) == 0 && System.nanoTime() - deadline > 0) {
                throw new RegexTimeoutException();
            }
        }
    }

    /** 정규식이 읽을 때마다 남은 시간을 세는 글자열. 글자는 text 그대로다. */
    private record Watched(String text, Budget budget) implements CharSequence {
        @Override
        public int length() {
            return text.length();
        }

        @Override
        public char charAt(int index) {
            budget.read();
            return text.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Watched(text.substring(start, end), budget);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /** criteria.NoteIndex의 문장 부분. */
    private static final class Index {
        final String body;
        final List<ReminderText.Sentence> sentences;
        private final int[] starts;

        Index(String body) {
            this.body = body;
            this.sentences = ReminderText.sentences(body);
            this.starts = sentences.stream().mapToInt(ReminderText.Sentence::start).toArray();
        }

        /** pos가 든 문장 번호. 어느 문장에도 들지 않으면 null. */
        Integer sentenceAt(int pos) {
            int lo = 0;
            int hi = starts.length;
            while (lo < hi) {   // bisect_right
                int mid = (lo + hi) >>> 1;
                if (pos < starts[mid]) {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
            int i = lo - 1;
            if (i >= 0 && sentences.get(i).start() <= pos && pos < sentences.get(i).end()) {
                return i;
            }
            return null;
        }
    }

    /** criteria.Corpus: 모든 노트의 key 색인. */
    public static final class Corpus {
        private final Map<String, Keys> byId = new LinkedHashMap<>();
        private final Map<String, List<String>> holders = new HashMap<>();
        private final Map<String, Integer> df = new HashMap<>();
        private final Map<String, Integer> topicCount = new HashMap<>();
        private final Map<Integer, Map<String, Set<String>>> topicKeys = new HashMap<>();
        private final Map<List<Object>, Set<String>> keyContexts = new HashMap<>();

        public Corpus(Collection<Keys> notes) {
            List<Keys> sorted = new ArrayList<>(notes);
            sorted.sort(Comparator.comparing(Keys::id, PYTHON_ORDER));
            Map<String, Set<String>> topics = new HashMap<>();
            for (Keys note : sorted) {
                if (byId.put(note.id(), note) != null) {
                    throw new IllegalArgumentException("같은 노트 id가 둘이다: " + note.id());
                }
                for (String key : note.keys()) {
                    df.merge(key, 1, Integer::sum);
                    holders.computeIfAbsent(key, k -> new ArrayList<>()).add(note.id());
                    if (note.topic() != null) {
                        topics.computeIfAbsent(key, k -> new HashSet<>()).add(note.topic());
                    }
                }
            }
            topics.forEach((key, set) -> topicCount.put(key, set.size()));
        }

        public int size() {
            return byId.size();
        }

        public boolean contains(String id) {
            return byId.containsKey(id);
        }

        Keys require(String id) {
            Keys note = byId.get(id);
            if (note == null) {
                throw new IllegalArgumentException("색인에 없는 노트다: " + id);
            }
            return note;
        }

        public int df(String key) {
            return df.getOrDefault(key, 0);
        }

        public int topicCount(String key) {
            return topicCount.getOrDefault(key, 0);
        }

        List<String> holders(String key) {
            return holders.getOrDefault(key, List.of());
        }

        /** 주제마다 그 주제 노트들에 나오는 key 가운데 df ≤ maxDf인 것. 미분류 노트는 세지 않는다. */
        private Map<String, Set<String>> topicKeys(int maxDf) {
            return topicKeys.computeIfAbsent(maxDf, m -> {
                Map<String, Set<String>> acc = new HashMap<>();
                for (Keys note : byId.values()) {
                    if (note.topic() != null) {
                        Set<String> set = acc.computeIfAbsent(note.topic(), t -> new HashSet<>());
                        for (String key : note.keys()) {
                            if (df(key) <= m) {
                                set.add(key);
                            }
                        }
                    }
                }
                return acc;
            });
        }

        /** 두 주제가 함께 가진 key 수 / 작은 쪽의 key 수. 주제가 없거나 key가 없으면 null. */
        Double topicOverlap(String a, String b, int maxDf) {
            Map<String, Set<String>> tk = topicKeys(maxDf);
            if (a == null || b == null) {
                return null;
            }
            Set<String> x = tk.getOrDefault(a, Set.of());
            Set<String> y = tk.getOrDefault(b, Set.of());
            if (x.isEmpty() || y.isEmpty()) {
                return null;
            }
            return (double) intersection(x, y) / Math.min(x.size(), y.size());
        }

        /** 주제 topic의 노트 가운데 key를 가진 노트들에 함께 나오는 key(df ≤ maxDf, key 자신 제외). topic이 null이면 비어 있다. */
        Set<String> keyContext(String key, String topic, int maxDf) {
            List<Object> cacheKey = java.util.Arrays.asList(key, topic, maxDf);
            return keyContexts.computeIfAbsent(cacheKey, k -> {
                Set<String> acc = new HashSet<>();
                if (topic != null) {
                    for (String id : holders(key)) {
                        Keys note = byId.get(id);
                        if (topic.equals(note.topic())) {
                            for (String other : note.keys()) {
                                if (!other.equals(key) && df(other) <= maxDf) {
                                    acc.add(other);
                                }
                            }
                        }
                    }
                }
                return acc;
            });
        }
    }
}
