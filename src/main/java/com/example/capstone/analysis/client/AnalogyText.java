package com.example.capstone.analysis.client;

import java.util.List;

/** 비슷한 개념 추천 문단의 글 규칙(계약 ai-openapi.yaml AiAnalogyParagraph). 글자 수는 코드 포인트로 센다. */
public final class AnalogyText {
    /** 제목 경로 줄의 상한. */
    public static final int HEADING_LINE = 200;
    private AnalogyText() { }

    /** 임베딩에 넣는 글: 제목 경로를 " > "로 이은 줄(200자에서 자름), 줄바꿈, text. 제목 경로가 비면 text만이다. */
    public static String embeddingText(List<String> headingPath, String text) {
        if (headingPath.isEmpty()) return text;
        return cut(String.join(" > ", headingPath), HEADING_LINE) + "\n" + text;
    }

    /** 앞에서부터 limit 코드 포인트까지. */
    public static String cut(String text, int limit) {
        return text.codePointCount(0, text.length()) <= limit ? text : text.substring(0, text.offsetByCodePoints(0, limit));
    }

    /** 공백을 뺀 글자 수. 공백은 AI(Python str.isspace)와 같은 문자다. */
    public static int nonspace(String text) {
        return (int) text.codePoints().filter(c -> !(Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85)).count();
    }

    /** [from, to)에 있는 줄바꿈 수. \r\n은 하나로 센다(AI의 줄 나눔과 같다). */
    public static int lineBreaks(String text, int from, int to) {
        int count = 0;
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' && !(i + 1 < to && text.charAt(i + 1) == '\n')) count++;
        }
        return count;
    }

    public static boolean lineBreak(char c) { return c == '\n' || c == '\r'; }
}
