package com.example.capstone.reminder.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 다른 뜻 판정(docs #77, api/rules.md "판정의 키")의 글 맞추기, 해시, 저장된 판정 고르기. DB·파일을 읽지 않는다.
 * <ul>
 *   <li>맞추기({@link #fit}): 줄바꿈(CRLF, LF, CR)을 각각 공백 한 칸으로 바꾸고 앞에서 600자(코드 포인트)까지만 쓴다. 그 밖에는 고치지 않는다
 *       (AI app/services/reminder/sense.py의 clip과 같다). 키워드·주제 이름·제목은 줄바꿈만 바꾼다({@link #oneLine}).</li>
 *   <li>해시({@link #hash}): 맞춘 지금 문장, LF 한 글자, 맞춘 예전 문장을 이은 글의 UTF-8 바이트에 대한 SHA-256(소문자 16진수 64자).
 *       주제 이름·제목·키워드의 표기는 넣지 않는다.</li>
 *   <li>쓸 수 있는 판정({@link #usable}): 저장된 판정 가운데 (key, 예전 노트)가 판정 쌍과 같고, 해시가 지금 계산한 것과 같고,
 *       질문 판(promptVersion)이 기준 설정과 같은 것. 모델 이름은 보지 않는다.</li>
 * </ul>
 */
public final class ReminderSense {
    /** AI에 보내는 문장의 길이 상한(코드 포인트). */
    public static final int SENTENCE_LIMIT = 600;

    private ReminderSense() {
    }

    /** 저장된 판정 하나(reminder_sense_decision의 한 행 가운데 판정을 가리는 데 쓰는 값). 사용자와 지금 노트는 읽은 범위가 정한다. */
    public record Decision(String keywordKey, String sourceNoteId, String sentenceSha256, String promptVersion, double sense, double explains) {
    }

    /** 줄바꿈(CRLF, LF, CR)을 각각 공백 한 칸으로 바꾼다. */
    public static String oneLine(String text) {
        return text.replace("\r\n", " ").replace("\n", " ").replace("\r", " ");
    }

    /** AI에 보내고 해시에 넣는 문장: 줄바꿈을 공백으로 바꾼 뒤 앞에서 600자(코드 포인트)까지. */
    public static String fit(String sentence) {
        String line = oneLine(sentence);
        if (line.codePointCount(0, line.length()) <= SENTENCE_LIMIT) {
            return line;
        }
        return line.substring(0, line.offsetByCodePoints(0, SENTENCE_LIMIT));
    }

    /**
     * AI가 400으로 거절하는 제어 문자가 없는가(AI app/api/v1/reminder.py의 _CONTROL): 탭·LF를 뺀 C0(U+0000~U+0008, U+000B~U+001F), NEL(U+0085),
     * 줄 구분자(U+2028), 문단 구분자(U+2029). LF·CR은 {@link #oneLine}이 공백으로 바꾸므로 맞춘 값에는 없다. 주제 이름·제목·문장·키워드 모두에 쓴다.
     */
    public static boolean acceptableText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c <= 0x08) || (c >= 0x0B && c <= 0x1F) || c == 0x85 || c == 0x2028 || c == 0x2029) {
                return false;
            }
        }
        return true;
    }

    /** 키워드로 보낼 수 있는가: 제어 문자가 없고({@link #acceptableText}) 곧은 큰따옴표(")가 없다(질문 문구가 키워드를 큰따옴표로 감싼다). */
    public static boolean acceptableKeyword(String keyword) {
        return acceptableText(keyword) && keyword.indexOf('"') < 0;
    }

    /**
     * 한 요청 안에서 키워드가 겹치는지 견줄 때의 값(AI reminder.folded: " ".join(keyword.split()).casefold()). 파이썬 isspace 공백으로 나눠 한 칸으로 잇고,
     * 대소문자를 소문자 → 대문자 → 소문자로 접은 뒤 끝 시그마(ς)를 σ로 바꾼다. ß·ẞ는 ss, ﬁ는 fi처럼 casefold가 접는 것을 접고, 터키어 ı처럼 casefold가
     * 접지 않는 것도 접는다. 그래서 AI보다 넓게 같다고 보아 겹친다고 볼 쌍을 더 많이 뺄 수는 있어도 AI가 겹친다고 보는 쌍을 놓치지 않는다.
     */
    public static String foldKeyword(String keyword) {
        StringBuilder joined = new StringBuilder();
        int i = 0;
        int n = keyword.length();
        while (i < n) {
            while (i < n && ReminderText.isSpace(keyword.codePointAt(i))) {
                i += Character.charCount(keyword.codePointAt(i));
            }
            int start = i;
            while (i < n && !ReminderText.isSpace(keyword.codePointAt(i))) {
                i += Character.charCount(keyword.codePointAt(i));
            }
            if (i > start) {
                if (!joined.isEmpty()) {
                    joined.append(' ');
                }
                joined.append(keyword, start, i);
            }
        }
        String folded = joined.toString().toLowerCase(java.util.Locale.ROOT).toUpperCase(java.util.Locale.ROOT).toLowerCase(java.util.Locale.ROOT);
        return folded.replace('ς', 'σ');
    }

    /** SHA-256(fit(지금 문장) + LF + fit(예전 문장)), 소문자 16진수 64자. 문장은 맞추기 전의 글을 준다. */
    public static String hash(String currentSentence, String sourceSentence) {
        String text = fit(currentSentence) + "\n" + fit(sourceSentence);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    /** 판정 쌍에 쓸 수 있는 판정. 없으면 null. */
    public static Decision usable(ReminderCriteria.SensePair pair, Map<List<String>, Decision> stored, String promptVersion) {
        Decision decision = stored.get(List.of(pair.key(), pair.source().noteId()));
        if (decision == null || !Objects.equals(decision.promptVersion(), promptVersion) || !decision.sentenceSha256().equals(pair.sentenceSha256())) {
            return null;
        }
        return decision;
    }

    /** 저장된 판정을 (keywordKey, 예전 노트 id) → 판정으로. 한 쌍에 판정은 하나다(기본 키). */
    public static Map<List<String>, Decision> byPair(Collection<Decision> decisions) {
        Map<List<String>, Decision> out = new HashMap<>();
        for (Decision decision : decisions) {
            out.put(List.of(decision.keywordKey(), decision.sourceNoteId()), decision);
        }
        return out;
    }

    /** 판정 쌍 가운데 쓸 수 있는 판정이 없는 것(순서 그대로). */
    public static List<ReminderCriteria.SensePair> undecided(List<ReminderCriteria.SensePair> pairs, Collection<Decision> stored, String promptVersion) {
        Map<List<String>, Decision> index = byPair(stored);
        List<ReminderCriteria.SensePair> out = new ArrayList<>();
        for (ReminderCriteria.SensePair pair : pairs) {
            if (usable(pair, index, promptVersion) == null) {
                out.add(pair);
            }
        }
        return out;
    }

    /** 판정이 이 쌍을 통과시키는가: 두 확률이 모두 문턱 이상(&gt;=). */
    public static boolean passes(Decision decision, ReminderCriteriaConfig.SenseDecision config) {
        return decision.sense() >= config.minSense() && decision.explains() >= config.minExplains();
    }
}
