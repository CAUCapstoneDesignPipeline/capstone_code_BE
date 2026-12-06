package com.example.capstone.reminder.domain;

import java.text.Normalizer;
import java.util.Locale;

/**
 * 전에 배운 내용 알림의 키워드 키. 이름을 NFC로 맞추고, 이어진 공백을 한 칸으로 줄이고, 양끝 공백을 지우고,
 * Locale.ROOT로 소문자로 바꾼 것이다. 그만 보기와 열람 기록이 저장하는 키이고, 조회가 분석 결과의 키워드와 견줄 때도
 * 같은 키를 만들도록 이 메서드를 쓴다.
 */
public final class ReminderKeyword {
    /** API가 받는 정규화한 키의 최대 길이(코드 포인트). 저장 열은 소문자 변환으로 늘 수 있는 여유를 둔다. */
    public static final int MAX_LENGTH = 200;

    private ReminderKeyword() {
    }

    public static String normalize(String name) {
        String text = Normalizer.normalize(name, Normalizer.Form.NFC).replaceAll("(?U)\\s+", " ");
        int start = text.startsWith(" ") ? 1 : 0;
        int end = text.length() > start && text.endsWith(" ") ? text.length() - 1 : text.length();
        return text.substring(start, end).toLowerCase(Locale.ROOT);
    }
}
