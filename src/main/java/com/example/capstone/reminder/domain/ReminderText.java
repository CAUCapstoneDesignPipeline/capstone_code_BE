package com.example.capstone.reminder.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 전에 배운 내용 알림의 기준(AI experiments/reminder/criteria.py)이 쓰는 글 다루기를 파이썬과 같은 결과가 나오게 옮긴 것.
 * 위치는 모두 Java 문자열 그대로의 UTF-16 단위다. 파이썬은 코드 포인트 위치로 계산한 뒤 UTF-16으로 바꾸지만, 문장을 끊는 글자와
 * 공백은 모두 BMP 안의 글자라 같은 곳에서 끊긴다. 글자 수 조건만 코드 포인트로 센다.
 * <ul>
 * <li>공백은 파이썬 str.isspace()와 같은 집합이다(Java의 Character.isWhitespace·String.strip과 다르다).</li>
 * <li>문자·숫자는 파이썬 str.isalnum()과 같은 범위(유니코드 L*, Nd, Nl, No)다.</li>
 * <li>문자열 순서는 파이썬처럼 코드 포인트 순이다(String.compareTo는 UTF-16 순이라 쓰지 않는다).</li>
 * </ul>
 */
public final class ReminderText {
    private static final Pattern QUOTE = Pattern.compile(">[ \\t]?");
    private static final Pattern HEADING = Pattern.compile("#{1,6}[ \\t]+");
    private static final Pattern BULLET = Pattern.compile("[-*+][ \\t]+");
    private static final Pattern NUMBERED = Pattern.compile("\\p{Nd}+\\.[ \\t]+");
    private static final List<Pattern> MARKERS = List.of(QUOTE, HEADING, BULLET, NUMBERED);

    private ReminderText() {
    }

    /** 문장 하나. start·end는 본문의 UTF-16 위치(end 미포함), level은 그 문장이 든 줄이 # 제목줄이면 #의 개수, 아니면 0이다. */
    public record Sentence(int start, int end, int level) {
    }

    /** 파이썬 str.isspace()와 같다. */
    public static boolean isSpace(int c) {
        return (c >= 0x09 && c <= 0x0D) || (c >= 0x1C && c <= 0x20) || c == 0x85 || c == 0xA0 || c == 0x1680
                || (c >= 0x2000 && c <= 0x200A) || c == 0x2028 || c == 0x2029 || c == 0x202F || c == 0x205F || c == 0x3000;
    }

    /** 파이썬 str.isalnum()과 같다(글자 하나). */
    public static boolean isAlnum(int c) {
        if (Character.isLetter(c)) {
            return true;
        }
        int type = Character.getType(c);
        return type == Character.DECIMAL_DIGIT_NUMBER || type == Character.LETTER_NUMBER || type == Character.OTHER_NUMBER;
    }

    /** 파이썬 lstrip() 뒤에 남는 첫 글자의 위치. 공백은 모두 BMP라 UTF-16 단위로 세도 같다. */
    public static int leftStripped(String text) {
        int i = 0;
        while (i < text.length() && isSpace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    /** 파이썬 rstrip() 뒤의 길이. */
    public static int rightStripped(String text) {
        int end = text.length();
        while (end > 0 && isSpace(text.charAt(end - 1))) {
            end--;
        }
        return end;
    }

    /** 파이썬 len(text): 코드 포인트 수. */
    public static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    /** 파이썬 문자열 비교(코드 포인트 순). */
    public static int compare(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i);
            int y = b.codePointAt(j);
            if (x != y) {
                return Integer.compare(x, y);
            }
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /** 파이썬 str.isascii(). */
    public static boolean isAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) >= 0x80) {
                return false;
            }
        }
        return true;
    }

    /**
     * criteria.split_sentences. 줄(\n)로 나눈 뒤 줄 안에서 . ? ! 뒤가 공백이거나 줄 끝이면 끊는다. |로 시작하는 표 줄은 줄 전체가 한 문장이다.
     * 문장은 앞의 마크다운 표시(>, #, -, *, +, 1.)와 양끝 공백을 뗀 구간이다.
     */
    public static List<Sentence> sentences(String body) {
        List<Sentence> out = new ArrayList<>();
        int pos = 0;
        int lineStart = 0;
        while (true) {
            int newline = body.indexOf('\n', lineStart);
            String raw = newline < 0 ? body.substring(lineStart) : body.substring(lineStart, newline);
            line(raw, pos, out);
            if (newline < 0) {
                break;
            }
            pos += raw.length() + 1;
            lineStart = newline + 1;
        }
        return out;
    }

    private static void line(String raw, int pos, List<Sentence> out) {
        int left = leftStripped(raw);
        if (raw.startsWith("|", left)) {
            int end = rightStripped(raw);
            if (left < end) {
                out.add(new Sentence(pos + left, pos + end, 0));
            }
            return;
        }
        int[] stripped = stripMarkers(raw);
        int s = stripped[0];
        int end = stripped[1];
        int level = stripped[2];
        int k = s;
        while (k < end) {
            char c = raw.charAt(k);
            if ((c == '.' || c == '?' || c == '!') && (k + 1 >= end || isSpace(raw.charAt(k + 1)))) {
                out.add(new Sentence(pos + s, pos + k + 1, level));
                s = k + 1;
                while (s < end && isSpace(raw.charAt(s))) {
                    s++;
                }
                k = s;
            } else {
                k++;
            }
        }
        if (s < end) {
            out.add(new Sentence(pos + s, pos + end, level));
        }
    }

    /** criteria._strip_markers: {시작, 끝(rstrip), 제목 수준}. */
    private static int[] stripMarkers(String raw) {
        int i = 0;
        int level = 0;
        while (true) {
            int j = i;
            while (j < raw.length() && (raw.charAt(j) == ' ' || raw.charAt(j) == '\t')) {
                j++;
            }
            Matcher found = null;
            Pattern which = null;
            for (Pattern marker : MARKERS) {
                Matcher m = marker.matcher(raw).region(j, raw.length());
                if (m.lookingAt()) {
                    found = m;
                    which = marker;
                    break;
                }
            }
            if (found == null) {
                i = j;
                break;
            }
            if (which == HEADING) {
                level = found.group().strip().length();
            }
            i = found.end();
        }
        return new int[] {i, rightStripped(raw), level};
    }

    /** 본문의 구간. start·end는 UTF-16 위치(end 미포함)다. */
    public record Span(int start, int end) {
    }

    /** criteria._BOLD. 파이썬의 \S는 str.isspace()가 아닌 글자이고 . 은 \n만 빼므로 UNIX_LINES다. */
    private static final Pattern BOLD;

    static {
        String nonSpace = "[^\\x{9}-\\x{D}\\x{1C}-\\x{20}\\x{85}\\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}]";
        BOLD = Pattern.compile("\\*\\*(?=" + nonSpace + ")(.+?)(?<=" + nonSpace + ")\\*\\*|__(?=" + nonSpace + ")(.+?)(?<=" + nonSpace + ")__",
                Pattern.UNIX_LINES);
    }

    /** criteria.bold_spans: 굵은 글씨(**...**, __...__) 안쪽 구간을 앞에서부터. 줄을 넘지 않는다. */
    public static List<Span> boldSpans(CharSequence body) {
        List<Span> out = new ArrayList<>();
        Matcher m = BOLD.matcher(body);
        while (m.find()) {
            int group = m.start(1) >= 0 ? 1 : 2;
            out.add(new Span(m.start(group), m.end(group)));
        }
        return out;
    }

    /**
     * criteria.title_hit의 token 방식: 정규화한 제목에 key가 있고 그 앞뒤가 문자·숫자가 아닌 곳이 있는가.
     * 다른 방식(equals, substring)은 기준 설정이 쓰지 않으므로 옮기지 않았다.
     */
    public static boolean titleHasToken(String key, String title) {
        if (key.isEmpty()) {
            return false;
        }
        int start = 0;
        while (true) {
            int i = title.indexOf(key, start);
            if (i < 0) {
                return false;
            }
            int j = i + key.length();
            boolean before = i == 0 || !isAlnum(title.codePointBefore(i));
            boolean after = j >= title.length() || !isAlnum(title.codePointAt(j));
            if (before && after) {
                return true;
            }
            start = i + 1;
        }
    }

    /** criteria.script_of: ASCII만이면 ascii, 한글이 있고 영문자가 없으면 hangul, 그 밖은 mixed. */
    public static String scriptOf(String key) {
        if (isAscii(key)) {
            return "ascii";
        }
        boolean hangul = false;
        boolean latin = false;
        for (int i = 0; i < key.length(); ) {
            int c = key.codePointAt(i);
            hangul |= (c >= 0xAC00 && c <= 0xD7A3) || (c >= 0x1100 && c <= 0x11FF) || (c >= 0x3130 && c <= 0x318F);
            latin |= (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
            i += Character.charCount(c);
        }
        return hangul && !latin ? "hangul" : "mixed";
    }

    /**
     * 언급 위치(UTF-16)를 파이썬이 쓰는 글자 경계로 맞춘다. 파이썬은 UTF-16 위치를 글자 위치로 바꾸므로 두 단위짜리 글자의 가운데를 가리키면
     * 그 글자의 앞이 된다.
     */
    static int boundary(String body, int at) {
        if (at > 0 && at < body.length() && Character.isLowSurrogate(body.charAt(at)) && Character.isHighSurrogate(body.charAt(at - 1))) {
            return at - 1;
        }
        return at;
    }
}
