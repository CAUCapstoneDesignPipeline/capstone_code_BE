package com.example.capstone.reminder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.reminder.config.ReminderCriteriaConfiguration;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteria.Mark;
import com.example.capstone.reminder.domain.ReminderCriteria.Mention;
import com.example.capstone.reminder.domain.ReminderCriteria.Note;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;
import com.example.capstone.reminder.domain.ReminderKeyword;
import com.example.capstone.reminder.domain.ReminderPattern;
import com.example.capstone.reminder.domain.ReminderText;
import com.example.capstone.reminder.domain.ReminderText.Sentence;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 전에 배운 내용 알림의 기준(ReminderCriteria)을 DB 없이 본다. 기준 값은 서버가 쓰는 reminder/criteria.json(= AI configs/production.json)이다.
 * 기대값은 AI experiments/reminder/criteria.py의 marks()가 같은 입력에 내는 결과다. 노트는 모두 지어낸 것이다.
 */
class ReminderCriteriaTest {
    static final ReminderCriteria CRITERIA = production();
    static final String DS = "topic-자료구조", DB = "topic-데이터베이스", OS = "topic-운영체제", NET = "topic-네트워크", AI = "topic-인공지능";
    static final String HASH_DEF = "해시 테이블은 키를 값에 대응시키는 자료 구조이다.";
    /** 예전 노트와 지금 노트. 다른 뜻 문턱(같이 나오는 개념의 겹침)을 넘도록 둘 다 충돌 처리를 말한다. 충돌 처리는 정의 꼴 문장이 없어 표시되지 않는다. */
    static final String OLD = HASH_DEF + " 충돌 처리가 필요하다.";
    static final String NOW = "인덱스는 해시 테이블로 만든다. 충돌 처리도 본다.";
    static final String[] BOTH = {"해시 테이블", "충돌 처리"};

    /** 운영 설정을 고쳐 만든 기준. */
    static ReminderCriteria criteria(java.util.function.Consumer<ObjectNode> change) {
        JsonMapper mapper = JsonMapper.builder().build();
        try (var in = ReminderCriteriaTest.class.getResourceAsStream("/reminder/criteria.json")) {
            ObjectNode config = (ObjectNode) mapper.readTree(in);
            change.accept(config);
            return new ReminderCriteria(ReminderCriteriaConfig.parse(config, mapper));
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static ReminderCriteria production() {
        try {
            return new ReminderCriteriaConfiguration().reminderCriteria(JsonMapper.builder().build());
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** 키워드 이름마다 본문에서 글자 그대로 같은 곳을 모두 언급으로 둔다. */
    static Note note(String id, String topic, Long when, String title, String body, String... labels) {
        List<ReminderCriteria.Concept> concepts = new ArrayList<>();
        for (String label : labels) {
            List<Mention> mentions = new ArrayList<>();
            for (int at = body.indexOf(label); at >= 0; at = body.indexOf(label, at + 1)) {
                mentions.add(new Mention(at, at + label.length(), label));
            }
            concepts.add(new ReminderCriteria.Concept(label, ReminderKeyword.normalize(label), mentions));
        }
        return new Note(id, topic, when, title, body, concepts, null);
    }

    static List<String> keys(List<Mark> marks) {
        return marks.stream().map(Mark::key).toList();
    }

    static List<String> sources(List<Mark> marks) {
        return marks.stream().map(m -> m.source().noteId()).toList();
    }

    // ---- 문장 나누기 ----

    @Test void 문장은_줄과_마침표_물음표_느낌표_뒤_공백에서_끊고_마크다운_표시와_양끝_공백을_뗀다() {
        String body = "# 해시 정리\n\n> - 해시는 빠르다. 3.14는 수다!  끝\n1. 첫째?\n  | 표 | 칸 |  \n１. 전각 숫자 목록\n#제목아님";
        List<Sentence> sentences = ReminderText.sentences(body);
        List<String> texts = sentences.stream().map(s -> body.substring(s.start(), s.end())).toList();
        assertEquals(List.of("해시 정리", "해시는 빠르다.", "3.14는 수다!", "끝", "첫째?", "| 표 | 칸 |", "전각 숫자 목록", "#제목아님"), texts);
        assertEquals(List.of(1, 0, 0, 0, 0, 0, 0, 0), sentences.stream().map(Sentence::level).toList());
    }

    @Test void 공백은_파이썬_isspace와_같고_위치는_UTF16_단위다() {
        // \u001c는 파이썬에서 공백이고 Java의 \s에는 없다. 😀는 UTF-16 두 단위다.
        String body = "😀 큐는 먼저 넣은 것을 먼저 꺼낸다.\u001c스택은 반대다. 끝";
        assertEquals(List.of(new Sentence(0, 22, 0), new Sentence(23, 31, 0), new Sentence(32, 33, 0)), ReminderText.sentences(body));
        assertEquals("hash table", ReminderKeyword.normalize("\u001cHash 　 TABLE\t"));
    }

    @Test void 제목_일치는_앞뒤가_문자나_숫자가_아닐_때만이다() {
        assertTrue(ReminderText.titleHasToken("해시", "03 해시 정리"));
        assertTrue(ReminderText.titleHasToken("tcp", "(tcp)"));
        assertFalse(ReminderText.titleHasToken("해시", "해시맵"));
        assertFalse(ReminderText.titleHasToken("tcp", "tcp2"));
        assertTrue(ReminderText.titleHasToken("tcp", "tcp2와 tcp"));
        assertEquals("hangul", ReminderText.scriptOf("해시 테이블"));
        assertEquals("mixed", ReminderText.scriptOf("b+ 트리"));
        assertEquals("ascii", ReminderText.scriptOf("tcp"));
    }

    // ---- 정의 꼴 패턴 여섯 개 ----

    @Test void 정의_꼴_패턴_여섯_개가_각각_제_꼴을_잡고_정의가_아닌_문장은_잡지_않는다() {
        List<ReminderPattern> patterns = CRITERIA.config().definitionPatterns();
        assertEquals(6, patterns.size());
        String[][] cases = {
            // 0: "X는 ...이다" 꼴(받침 없는 명사 + 다, 말한다 등)
            {"해시 테이블", "- **해시 테이블**(hash table)은 키를 값에 대응시키는 구조다.", "해시 테이블은 빠르게 만든다."},
            // 1: "X란 ..."
            {"정규화", "정규화란 중복을 줄이는 일", "정규화를 했다"},
            // 2: "X라고 한다"
            {"세마포어", "이 정수 변수를 세마포어라고 한다", "세마포어를 쓴다"},
            // 3: "X: 설명"(한글 네 글자 이상)
            {"tcp", "TCP: 연결을 맺고 순서를 보장하는 전송 계층", "TCP: 3-way"},
            // 4: "X is ..."
            {"round robin", "Round Robin is a scheduling policy", "We use round robin here"},
            // 5: 표의 "| X | 설명 |"
            {"캐시 메모리", "| 캐시 메모리 | 자주 쓰는 데이터를 둔 빠른 저장소 |", "| 캐시 메모리 | 1 |"},
        };
        for (int i = 0; i < cases.length; i++) {
            String key = cases[i][0];
            assertTrue(patterns.get(i).withKey(key).matcher(cases[i][1]).find(), "패턴 " + i + "이 잡아야 함: " + cases[i][1]);
            for (ReminderPattern pattern : patterns) {
                assertFalse(pattern.withKey(key).matcher(cases[i][2]).find(), "정의가 아님: " + cases[i][2]);
            }
        }
        // 대소문자를 유니코드 기준으로 가리지 않는다
        assertTrue(patterns.get(4).withKey("ω 표기").matcher("Ω 표기 is an asymptotic bound").find());
    }

    @Test void 제목줄_원본_물음으로_끝나는_문장은_후보에서_빼고_정의_꼴인_첫_문장을_보인다() {
        String old = "# 해시 테이블은 자료 구조이다\n원본 해시 테이블은 표이다.\n해시 테이블은 무엇인가?\n해시 테이블을 만든다. 충돌 처리가 필요하다.\n" + HASH_DEF;
        Note n = note("n", DB, 5000L, "인덱스", NOW, BOTH);
        List<Mark> marks = CRITERIA.marks(n, List.of(note("o", DS, 1000L, "자료구조 정리", old, BOTH), n), Set.of());
        assertEquals(1, marks.size());
        assertEquals(new ReminderCriteria.Source("o", 74, 102, HASH_DEF), marks.getFirst().source());
        assertEquals(old.length(), marks.getFirst().source().end());
        // 정의 꼴 문장이 없으면 그 노트는 쓰지 않는다
        Note plain = note("o", DS, 1000L, "자료구조 정리", "해시 테이블을 만든다. 충돌 처리가 필요하다.\n해시 테이블은 무엇인가?", BOTH);
        assertTrue(CRITERIA.marks(n, List.of(plain, n), Set.of()).isEmpty());
    }

    // ---- 시점과 주제 ----

    @Test void 운영_기준의_시점은_앞서면_earlier_같으면_unknown_나중이면_빼고_값이_없으면_unknown이다() {
        // 학기 순번: 2023 1학기 8092, 2023 2학기 8094
        assertEquals("earlier", timing(CRITERIA, 8094L, 8092L));
        assertEquals("earlier", timing(CRITERIA, 8094L, 8093L));
        assertEquals("unknown", timing(CRITERIA, 8094L, 8094L));
        assertNull(timing(CRITERIA, 8094L, 8095L));
        assertEquals("unknown", timing(CRITERIA, 8094L, null));
        assertEquals("unknown", timing(CRITERIA, null, 8095L));
        assertEquals("unknown", timing(CRITERIA, null, null));
    }

    @Test void 시점_창은_설정_값을_그대로_쓴다() {
        ReminderCriteria wide = criteria(c -> ((ObjectNode) c.path("timing")).put("window", 2));
        assertEquals("earlier", timing(wide, 10L, 7L));
        assertEquals("unknown", timing(wide, 10L, 8L));
        assertEquals("unknown", timing(wide, 10L, 12L));
        assertNull(timing(wide, 10L, 13L));
    }

    private static String timing(ReminderCriteria criteria, Long now, Long old) {
        Note n = note("n", DB, now, "인덱스", NOW, BOTH);
        List<Mark> marks = criteria.marks(n, List.of(note("o", DS, old, "자료구조", OLD, BOTH), n), Set.of());
        return marks.isEmpty() ? null : marks.getFirst().timing();
    }

    @Test void 학기_순번은_연도_곱하기_4에_학기_차례를_더하고_하나라도_없으면_null이다() {
        assertEquals(8088L, ReminderCriteria.termOrdinal(2022, "first"));
        assertEquals(8089L, ReminderCriteria.termOrdinal(2022, "summer"));
        assertEquals(8090L, ReminderCriteria.termOrdinal(2022, "second"));
        assertEquals(8091L, ReminderCriteria.termOrdinal(2022, "winter"));
        assertEquals(8092L, ReminderCriteria.termOrdinal(2023, "first"));   // 2022 겨울 다음
        assertNull(ReminderCriteria.termOrdinal(null, null));
        assertNull(ReminderCriteria.termOrdinal(2022, null));
        assertNull(ReminderCriteria.termOrdinal(null, "first"));
        assertThrows(IllegalArgumentException.class, () -> ReminderCriteria.termOrdinal(2022, "spring"));
    }

    @Test void 주제가_같은_노트와_미분류끼리는_견주지_않고_미분류와_주제_있는_노트는_견준다() {
        Note n = note("n", DS, 5000L, "인덱스", NOW, BOTH);
        assertTrue(CRITERIA.marks(n, List.of(note("o", DS, 1000L, "자료구조", OLD, BOTH), n), Set.of()).isEmpty());
        Note loose = note("n", null, 5000L, "인덱스", NOW, BOTH);
        assertTrue(CRITERIA.marks(loose, List.of(note("o", null, 1000L, "자료구조", OLD, BOTH), loose), Set.of()).isEmpty());
        assertEquals(List.of("해시 테이블"), keys(CRITERIA.marks(loose, List.of(note("o", DS, 1000L, "자료구조", OLD, BOTH), loose), Set.of())));
    }

    // ---- 흔한 키워드와 모양 ----

    @Test void 키워드를_가진_노트가_max_5_15퍼센트를_넘으면_흔한_키워드라_뺀다() {
        String[] topics = {DS, DB, OS};
        List<Note> notes = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            notes.add(note("o" + i, topics[i % 3], 1000L + i, "정리 " + i, OLD, BOTH));
        }
        Note n = note("n", NET, 9000L, "인덱스", NOW, BOTH);
        notes.add(n);
        assertTrue(CRITERIA.marks(n, notes, Set.of()).isEmpty());   // df 6 > max(5, floor(6 × 0.15))
        notes.remove(4);
        assertEquals(List.of("해시 테이블"), keys(CRITERIA.marks(n, notes, Set.of())));   // df 5
        // 노트가 40개면 문턱은 floor(40 × 0.15) = 6이라 df 6은 통과하고, 41개에 df 7이면 floor(6.15) = 6을 넘는다
        List<Note> many = new ArrayList<>(notes);
        many.add(note("o4", OS, 1004L, "정리 4", OLD, BOTH));
        for (int i = 0; i < 34; i++) {
            many.add(note("x" + i, OS, 1000L, "기타 " + i, "다른 이야기다.", "다른 이야기"));
        }
        assertEquals(40, many.size());
        assertEquals(List.of("해시 테이블"), keys(CRITERIA.marks(n, many, Set.of())));
        many.add(note("o5", OS, 1005L, "정리 5", OLD, BOTH));
        assertTrue(CRITERIA.marks(n, many, Set.of()).isEmpty());
    }

    @Test void 서로_다른_주제_다섯_개에_나오는_키워드는_뺀다() {
        Note n = note("n", AI, 9000L, "인덱스", NOW, BOTH);
        List<Note> notes = new ArrayList<>(List.of(n, note("o0", DS, 1000L, "a", OLD, BOTH), note("o1", DB, 1000L, "b", OLD, BOTH),
                note("o2", OS, 1000L, "c", OLD, BOTH)));
        assertEquals(List.of("o0"), sources(CRITERIA.marks(n, notes, Set.of())));   // 주제 4개
        notes.add(note("o3", NET, 1000L, "d", OLD, BOTH));
        assertTrue(CRITERIA.marks(n, notes, Set.of()).isEmpty());                   // 주제 5개 > 4
    }

    @Test void 두_글자_미만과_공백_없는_네_글자_이하_한글_낱말은_뺀다() {
        String old = "큐는 먼저 넣은 것을 먼저 꺼내는 구조다. 프로세스는 실행 중인 프로그램이다. 가상메모리는 큰 주소 공간을 주는 기법이다. "
                + "B+ 트리는 균형 잡힌 탐색 트리다. 이진탐색트리는 정렬된 트리다. 충돌 처리가 필요하다.";
        String now = "큐와 프로세스와 가상메모리와 B+ 트리와 이진탐색트리를 쓴다. 충돌 처리도 본다.";
        String[] labels = {"큐", "프로세스", "가상메모리", "B+ 트리", "이진탐색트리", "충돌 처리"};
        Note n = note("n", DS, 5000L, "자료구조", now, labels);
        // 큐(1글자)와 프로세스(공백 없는 한글 4글자)는 빠지고 가상메모리(5글자), B+ 트리(공백과 영문), 이진탐색트리(6글자)는 남는다
        assertEquals(List.of("b+ 트리", "가상메모리", "이진탐색트리"),
                keys(CRITERIA.marks(n, List.of(note("o", OS, 1000L, "운영체제", old, labels), n), Set.of())));
    }

    // ---- 다른 뜻 두 문턱 ----

    @Test void 두_주제가_함께_가진_개념_비율이_0_035_미만이면_뺀다() {
        // 두 주제가 함께 가진 개념은 해시 테이블과 충돌 처리 둘이다. 주제마다 개념이 57개면 2/57 = 0.0351로 통과, 58개면 2/58 = 0.0345로 뺀다
        assertEquals(List.of("해시 테이블"), keys(overlapCase(55)));
        assertTrue(overlapCase(56).isEmpty());
    }

    /** 주제마다 다른 노트 하나에 서로 겹치지 않는 개념을 fill개 더한다. 키워드와 같이 나오는 개념은 그대로라 두 번째 문턱은 통과한다. */
    private static List<Mark> overlapCase(int fill) {
        String[] mine = new String[fill];
        String[] theirs = new String[fill];
        for (int i = 0; i < fill; i++) {
            mine[i] = "자료 개념 " + i;
            theirs[i] = "디비 개념 " + i;
        }
        Note n = note("n", DB, 5000L, "인덱스", NOW, BOTH);
        return CRITERIA.marks(n, List.of(note("o", DS, 1000L, "자료구조", OLD, BOTH), n,
                note("o-fill", DS, 1000L, "자료 모음", String.join(". ", mine) + ".", mine),
                note("n-fill", DB, 1000L, "디비 모음", String.join(". ", theirs) + ".", theirs)), Set.of());
    }

    @Test void 키워드와_같이_나오는_개념이_두_과목에서_겹치지_않으면_뺀다() {
        // 두 주제는 정렬을 함께 가져 주제 겹침은 높다. 해시 테이블과 같이 나오는 개념은 자료구조 쪽 체이닝, 데이터베이스 쪽 인덱스라 겹침이 0이다
        Note o = note("o", DS, 1000L, "자료구조", HASH_DEF + " 체이닝을 쓴다.", "해시 테이블", "체이닝");
        Note o2 = note("o2", DS, 1000L, "정렬", "정렬은 순서를 맞추는 일이다.", "정렬");
        Note n = note("n", DB, 5000L, "인덱스", "인덱스는 해시 테이블로 만든다.", "해시 테이블", "인덱스");
        Note n2 = note("n2", DB, 5000L, "정렬 조회", "정렬해서 읽는다.", "정렬");
        assertTrue(CRITERIA.marks(n, List.of(o, o2, n, n2), Set.of()).isEmpty());
        // 지금 노트도 체이닝을 말하면 겹침이 생겨 통과한다
        Note chaining = note("n", DB, 5000L, "인덱스", "인덱스는 해시 테이블로 만든다. 체이닝도 쓴다.", "해시 테이블", "인덱스", "체이닝");
        assertEquals(List.of("해시 테이블"), keys(CRITERIA.marks(chaining, List.of(o, o2, chaining, n2), Set.of())));
    }

    // ---- 순서와 상한 ----

    @Test void 키워드마다_예전_노트는_제목_일치_언급_수_시점이_앞선_노트_id_순으로_하나다() {
        Note n = note("n", DB, 9000L, "인덱스", NOW, BOTH);
        Note many = note("a-many", DS, 1000L, "정리", OLD + " 해시 테이블을 쓴다. 해시 테이블을 또 쓴다.", BOTH);
        Note titled = note("b-titled", OS, 2000L, "해시 테이블 정리", OLD, BOTH);
        Note early = note("c-early", NET, 500L, "정리", OLD, BOTH);
        Note late = note("d-late", NET, 1500L, "정리", OLD, BOTH);
        assertEquals(List.of("b-titled"), sources(CRITERIA.marks(n, List.of(n, many, titled, early, late), Set.of())));
        assertEquals(List.of("a-many"), sources(CRITERIA.marks(n, List.of(n, many, early, late), Set.of())));
        assertEquals(List.of("c-early"), sources(CRITERIA.marks(n, List.of(n, early, late), Set.of())));
        assertEquals(List.of("a-same"), sources(CRITERIA.marks(n, List.of(n, early, note("a-same", OS, 500L, "정리", OLD, BOTH)), Set.of())));
        // 시점(학기)이 없는 노트는 뒤다
        assertEquals(List.of("c-early"), sources(CRITERIA.marks(n, List.of(n, early, note("0-undated", OS, null, "정리", OLD, BOTH)), Set.of())));
    }

    @Test void 표시는_제목_일치_언급_수_키_순으로_다섯_개이고_그만_보기한_키워드는_빠진다() {
        String[] labels = {"가상 메모리", "스택 프레임", "세마포어 변수", "트랜잭션 격리", "캐시 메모리", "DNS 질의", "Round Robin", "충돌 처리"};
        StringBuilder old = new StringBuilder();
        for (int i = 0; i < labels.length - 1; i++) {
            old.append(labels[i]).append("는 운영체제가 관리하는 단위이다.\n");
        }
        old.append("캐시 메모리를 다시 쓴다.\n충돌 처리가 필요하다.\n");   // 캐시 메모리는 언급 2
        Note o = note("o", OS, 1000L, "Round Robin 정리", old.toString(), labels);   // Round Robin은 제목 일치
        StringBuilder now = new StringBuilder();
        for (String label : labels) {
            now.append("여기서 ").append(label).append("을 본다.\n");
        }
        Note n = note("n", DS, 5000L, "자료구조", now.toString(), labels);
        List<Mark> marks = CRITERIA.marks(n, List.of(o, n), Set.of());
        assertEquals(List.of("round robin", "캐시 메모리", "dns 질의", "가상 메모리", "세마포어 변수"), keys(marks));
        assertEquals("Round Robin", marks.getFirst().label());
        assertEquals(1.0, marks.getFirst().score());
        assertEquals(new Mention(102, 113, "Round Robin"), marks.getFirst().current());
        List<Mark> dismissed = CRITERIA.marks(n, List.of(o, n), Set.of("round robin", "dns 질의"));
        assertEquals(List.of("캐시 메모리", "가상 메모리", "세마포어 변수", "스택 프레임", "트랜잭션 격리"), keys(dismissed));
    }

    // ---- 지금 노트에서의 비중 ----

    static final String[] RANKED = {"캐시 메모리", "가상 메모리", "스택 프레임", "세마포어 변수", "트랜잭션 격리", "DNS 질의", "Round Robin"};

    /**
     * 예전 노트는 일곱 키워드를 모두 정의하고(제목 일치 없음, 언급 수 Round Robin 3, DNS 질의 2, 나머지 1), 지금 노트는 제목에 캐시 메모리,
     * 제목줄에 가상 메모리, 굵은 글씨 구간 안에 스택 프레임이 있고 세마포어 변수를 세 번, 트랜잭션 격리를 두 번 말한다.
     */
    private static List<String> ranked(ReminderCriteria criteria) {
        StringBuilder old = new StringBuilder();
        for (String label : RANKED) {
            old.append(label).append("는 운영체제가 관리하는 단위이다.\n");
        }
        old.append("DNS 질의를 다시 쓴다.\nRound Robin을 다시 쓴다. Round Robin을 또 쓴다.\n");
        String now = "# 가상 메모리\n\n**스택 프레임 구조**를 본다. 세마포어 변수와 세마포어 변수와 세마포어 변수를 본다. 트랜잭션 격리와 트랜잭션 격리를 본다.\n"
                + "캐시 메모리도 본다. DNS 질의도 본다. Round Robin도 본다.\n";
        Note o = note("o", OS, 8090L, "운영체제 정리", old.toString(), RANKED);
        Note n = note("n", DS, 8092L, "캐시 메모리 실습", now, RANKED);
        return keys(criteria.marks(n, List.of(o, n), Set.of()));
    }

    private static ReminderCriteria rank(String... names) {
        return criteria(c -> {
            var list = ((ObjectNode) c.path("rank")).putArray("current");
            for (String name : names) {
                list.add(name);
            }
        });
    }

    @Test void 운영_기준은_제목이나_소제목_굵은_글씨_지금_노트의_언급_수_순으로_고른다() {
        // 기대값은 criteria.py의 marks()가 같은 입력에 낸 결과다
        assertEquals(List.of("가상 메모리", "캐시 메모리", "스택 프레임", "세마포어 변수", "트랜잭션 격리"), ranked(CRITERIA));
    }

    @Test void 지금_노트에서의_비중은_이름마다_따로_매길_수_있고_비어_있으면_예전_순서다() {
        assertEquals(List.of("round robin", "dns 질의", "가상 메모리", "세마포어 변수", "스택 프레임"), ranked(rank()));
        assertEquals(List.of("캐시 메모리", "round robin", "dns 질의", "가상 메모리", "세마포어 변수"), ranked(rank("title")));
        assertEquals(List.of("가상 메모리", "round robin", "dns 질의", "세마포어 변수", "스택 프레임"), ranked(rank("heading")));
        assertEquals(List.of("스택 프레임", "round robin", "dns 질의", "가상 메모리", "세마포어 변수"), ranked(rank("bold")));
        assertEquals(List.of("세마포어 변수", "트랜잭션 격리", "round robin", "dns 질의", "가상 메모리"), ranked(rank("mentions")));
        assertEquals(List.of("가상 메모리", "캐시 메모리", "round robin", "dns 질의", "세마포어 변수"), ranked(rank("title_or_heading")));
        assertEquals(List.of("세마포어 변수", "트랜잭션 격리", "스택 프레임", "round robin", "dns 질의"), ranked(rank("mentions", "bold")));
    }

    @Test void 굵은_글씨는_언급이_구간_안에_완전히_들어_있을_때이고_파이썬과_같은_구간을_찾는다() {
        String body = "**스택 프레임** 그리고 __큐__와 ** 공백 ** 과 **줄\n넘김** 그리고 😀**캐시**";
        List<String> spans = ReminderText.boldSpans(body).stream().map(span -> body.substring(span.start(), span.end())).toList();
        assertEquals(List.of("스택 프레임", "큐", "캐시"), spans);
        // 언급의 일부만 구간에 걸치면 굵은 글씨가 아니다. 둘 다 굵은 글씨가 아니면 키 순이라 뮤텍스 잠금이 앞이다(기대값은 criteria.py의 결과)
        String old = "세마포어 변수는 정수 하나로 접근을 막는 도구이다. 뮤텍스 잠금은 한 번에 하나만 들어가게 하는 도구이다.";
        Note o = note("o", OS, 8090L, "운영체제", old, "세마포어 변수", "뮤텍스 잠금");
        ReminderCriteria bold = rank("bold");
        String partial = "**세마포어** 변수로 막고 뮤텍스 잠금도 쓴다.";
        Note n = new Note("n", DS, 8092L, "정리", partial, List.of(
                new ReminderCriteria.Concept("세마포어 변수", "세마포어 변수", List.of(new Mention(2, partial.indexOf(" 변수") + 3, "세마포어** 변수"))),
                note("x", DS, 8092L, "정리", partial, "뮤텍스 잠금").concepts().getFirst()), null);
        assertEquals(List.of("뮤텍스 잠금", "세마포어 변수"), keys(bold.marks(n, List.of(o, n), Set.of())));
        Note whole = note("n", DS, 8092L, "정리", "**세마포어 변수**로 막고 뮤텍스 잠금도 쓴다.", "세마포어 변수", "뮤텍스 잠금");
        assertEquals(List.of("세마포어 변수", "뮤텍스 잠금"), keys(bold.marks(whole, List.of(o, whole), Set.of())));
    }

    @Test void 굵은_글씨_훑기는_파이썬_정규식과_짧은_글자열_모두에서_같은_구간을_낸다() {
        // criteria._BOLD를 그대로 옮긴 정규식(\S는 str.isspace()가 아닌 글자, . 은 \n만 뺀다)과 견준다. 대리 쌍의 두 반쪽을 따로 넣어 짝 없는 것도 보고,
        // 닫은 뒤 바로 다시 여는 경우("**a***b**")까지 들도록 대리 쌍을 뺀 글자로는 아홉 글자까지 본다
        String nonSpace = "[^\\x{9}-\\x{D}\\x{1C}-\\x{20}\\x{85}\\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}]";
        java.util.regex.Pattern regex = java.util.regex.Pattern.compile("\\*\\*(?=" + nonSpace + ")(.+?)(?<=" + nonSpace + ")\\*\\*|__(?=" + nonSpace
                + ")(.+?)(?<=" + nonSpace + ")__", java.util.regex.Pattern.UNIX_LINES);
        sameBoldSpans(regex, new char[] {'*', '_', ' ', '\n', 'a', '\uD83D', '\uDE00'}, 7);
        sameBoldSpans(regex, new char[] {'*', '_', ' ', '\n', 'a'}, 9);
    }

    private static void sameBoldSpans(java.util.regex.Pattern regex, char[] alphabet, int maxLength) {
        for (int length = 0; length <= maxLength; length++) {
            int total = (int) Math.pow(alphabet.length, length);
            for (int code = 0; code < total; code++) {
                StringBuilder text = new StringBuilder();
                for (int i = 0, rest = code; i < length; i++, rest /= alphabet.length) {
                    text.append(alphabet[rest % alphabet.length]);
                }
                List<ReminderText.Span> expected = new ArrayList<>();
                java.util.regex.Matcher m = regex.matcher(text);
                while (m.find()) {
                    int group = m.start(1) >= 0 ? 1 : 2;
                    expected.add(new ReminderText.Span(m.start(group), m.end(group)));
                }
                assertEquals(expected, ReminderText.boldSpans(text), text.toString());
            }
        }
    }

    @Test void 닫히지_않는_굵은_글씨가_이어진_긴_한_줄도_빨리_훑는다() {
        // 정규식으로는 여는 ** 마다 줄 끝까지 다시 읽어 줄 길이의 제곱으로 느려졌다
        String line = "**a ".repeat(5_000);
        assertEquals(20_000, line.length());
        long started = System.nanoTime();
        assertEquals(List.of(), ReminderText.boldSpans(line));
        assertEquals(List.of(new ReminderText.Span(line.length() + 3, line.length() + 4)), ReminderText.boldSpans(line + "\n**b**"));
        assertTrue(System.nanoTime() - started < java.time.Duration.ofMillis(100).toNanos(), "20,000자 한 줄을 0.1초 안에 훑어야 함");
    }

    // ---- 서버의 입력 ----

    @Test void 예전_노트의_문장이_지금_본문에_없으면_다음_순위의_노트를_쓴다() {
        Note n = note("n", DB, 9000L, "인덱스", NOW, BOTH);
        Note titled = note("a", OS, 2000L, "해시 테이블", OLD, BOTH);
        Note other = note("b", DS, 1000L, "정리", OLD, BOTH);
        assertEquals(List.of("a"), sources(CRITERIA.marks(n, List.of(n, titled, other), Set.of())));
        Note edited = new Note("a", OS, 2000L, "해시 테이블", OLD, titled.concepts(), "본문을 고쳤다.");
        assertEquals(List.of("b"), sources(CRITERIA.marks(n, List.of(n, edited, other), Set.of())));
        Note kept = new Note("a", OS, 2000L, "해시 테이블", OLD, titled.concepts(), "앞에 더 썼다. " + HASH_DEF);
        assertEquals(List.of("a"), sources(CRITERIA.marks(n, List.of(n, kept, other), Set.of())));
    }

    // ---- 긴 공백 ----

    @Test void 겹친_공백_수량자를_풀어_쓴_정규식은_같은_글자열을_받는다() throws IOException {
        // 운영 설정의 정의 꼴 패턴은 모두 키워드 뒤의 \s*(?:(...))?\s*(?:**|__|`)?\s* 를 풀어 쓴다
        List<String> raw = new ArrayList<>();
        try (var in = ReminderCriteriaTest.class.getResourceAsStream("/reminder/criteria.json")) {
            JsonMapper.builder().build().readTree(in).path("sentence").path("definition_patterns").forEach(p -> raw.add(p.asString()));
        }
        assertEquals(6, raw.size());
        String tangled = "\\s*(?:\\([^()\\n]{1,40}\\))?\\s*(?:\\*\\*|__|`)?\\s*";
        String untangled = "(?:\\s*(?:\\([^()\\n]{1,40}\\)))?(?:\\s*(?:\\*\\*|__|`))?\\s*";
        for (String p : raw) {
            assertTrue(p.contains(tangled), p);
            assertEquals(p.replace(tangled, untangled), ReminderPattern.untangle(p));
        }
        // 바꾸기 전과 뒤가 짧은 글자열 모두에서 같은 답을 낸다. 수량자가 더 붙은 \s*와 글자 묶음 안의 글자는 바꾸지 않는다
        String before = "a\\s*(?:\\(b\\))?\\s*(?:\\*|_)?\\s*c";
        String after = ReminderPattern.untangle(before);
        assertEquals("a(?:\\s*(?:\\(b\\)))?(?:\\s*(?:\\*|_))?\\s*c", after);
        java.util.regex.Pattern x = java.util.regex.Pattern.compile(before);
        java.util.regex.Pattern y = java.util.regex.Pattern.compile(after);
        char[] alphabet = {'a', 'b', 'c', ' ', '(', ')', '*', '_'};
        for (int length = 0; length <= 6; length++) {
            int total = (int) Math.pow(alphabet.length, length);
            for (int code = 0; code < total; code++) {
                StringBuilder text = new StringBuilder();
                for (int i = 0, rest = code; i < length; i++, rest /= alphabet.length) {
                    text.append(alphabet[rest % alphabet.length]);
                }
                assertEquals(x.matcher(text).find(), y.matcher(text).find(), text.toString());
            }
        }
        for (String same : List.of("a\\s*(?:b)?\\s*?c", "a\\s*(?:b)??\\s*c", "[\\s*(?:b)?\\s*]", "a\\\\s*(?:b)?\\s*c", "a\\s*(?:b")) {
            assertEquals(same, ReminderPattern.untangle(same));
        }
    }

    @Test void 키워드_뒤에_공백이_2000자_이어진_문장도_정의_꼴인지_빨리_가린다() {
        String key = "캐시 메모리";
        String spaces = " ".repeat(2000);
        // 정의 꼴 패턴 여섯 개의 키워드 앞뒤 모양이고 모두 정의가 아니다. 바꾸기 전에는 공백 400자에 패턴 하나가 0.2~0.6초, 2000자에 수십 초였다
        String old = String.join("\n", key + spaces + "x", key + ":" + spaces + "x", "| " + key + " |" + spaces + "x |", "- " + key + spaces + "은 x",
                "충돌 처리가 필요하다.");
        String now = "인덱스는 캐시 메모리로 만든다. 충돌 처리도 본다.";
        Note n = note("n", DB, 9000L, "인덱스", now, key, "충돌 처리");
        long started = System.nanoTime();
        assertTrue(CRITERIA.marks(n, List.of(n, note("o", DS, 1000L, "정리", old, key, "충돌 처리")), Set.of()).isEmpty());
        // 같은 노트에 정의 문장이 더 있으면 그 문장을 보인다
        String def = "캐시 메모리는 자주 쓰는 데이터를 둔 빠른 저장소이다.";
        List<Mark> marks = CRITERIA.marks(n, List.of(n, note("o", DS, 1000L, "정리", old + "\n" + def, key, "충돌 처리")), Set.of());
        assertEquals(List.of(key), keys(marks));
        assertEquals(def, marks.getFirst().source().text());
        assertTrue(System.nanoTime() - started < ReminderCriteria.REGEX_LIMIT.toNanos(), "두 번의 계산이 정규식 상한 안에 끝나야 함");
    }

    @Test void 정규식이_시간_상한을_넘으면_더_돌지_않고_실패한다() {
        // "X:" 뒤 공백은 남은 글자를 다시 훑는 미리 보기 때문에 공백 수의 제곱으로 느려진다(공백 5만 자에 패턴 하나가 10초 넘게 걸린다)
        String key = "캐시 메모리";
        String old = key + ":" + " ".repeat(50_000) + "x\n충돌 처리가 필요하다.";
        Note n = note("n", DB, 9000L, "인덱스", "인덱스는 캐시 메모리로 만든다. 충돌 처리도 본다.", key, "충돌 처리");
        Note o = note("o", DS, 1000L, "정리", old, key, "충돌 처리");
        long started = System.nanoTime();
        assertThrows(ReminderCriteria.RegexTimeoutException.class, () -> CRITERIA.marks(n, List.of(n, o), Set.of()));
        assertTrue(System.nanoTime() - started < ReminderCriteria.REGEX_LIMIT.toNanos() * 3, "상한을 넘은 뒤 곧 멈춰야 함");
    }

    @Test void 서버의_두_단계_입력은_전체_입력과_같은_표시를_낸다() {
        Note n = note("n", DB, 9000L, "인덱스", NOW, BOTH);
        Note a = note("a", OS, 2000L, "해시 테이블", OLD, BOTH);
        Note b = note("b", DS, 1000L, "정리", "다른 노트다.", "다른 노트");
        ReminderCriteria.Corpus corpus = new ReminderCriteria.Corpus(List.of(n.keys(), a.keys(), b.keys()));
        assertEquals(Set.of("a"), CRITERIA.sources("n", corpus, Set.of()));
        assertEquals(CRITERIA.marks(n, List.of(n, a, b), Set.of()), CRITERIA.marks(n, corpus, java.util.Map.of("n", n, "a", a), Set.of()));
        assertEquals(Set.of(), CRITERIA.sources("n", corpus, Set.of("해시 테이블", "충돌 처리")));
        assertThrows(IllegalArgumentException.class, () -> CRITERIA.marks(n, corpus, java.util.Map.of("n", n), Set.of()));
    }
}
