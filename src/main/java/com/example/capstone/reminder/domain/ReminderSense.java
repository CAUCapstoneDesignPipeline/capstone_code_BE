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
