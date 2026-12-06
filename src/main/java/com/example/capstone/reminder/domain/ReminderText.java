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

    /**
     * criteria.bold_spans: 굵은 글씨(**...**, __...__) 안쪽 구간을 앞에서부터. 줄을 넘지 않는다.
     * <p>
     * 파이썬의 {@code \*\*(?=\S)(.+?)(?<=\S)\*\*|__(?=\S)(.+?)(?<=\S)__}(finditer)와 같은 구간을 정규식 없이 한 번 훑어 찾는다. 정규식은 닫히지
     * 않는 ** 가 긴 한 줄에 이어지면 여는 곳마다 줄 끝까지 다시 읽어 줄 길이의 제곱으로 느려진다. 여는 곳 p(** 와 그 뒤의 공백이 아닌 글자)에서
     * 정규식이 고르는 닫는 곳은 p+3부터 같은 줄에서 처음 나오는, 앞 글자가 공백이 아닌 ** 이므로 그 위치를 뒤에서부터 한 번 계산해 둔다.
     * 짝이 없으면 다음 글자에서, 찾으면 닫는 ** 뒤에서 다시 찾는다. ** 와 __ 는 여는 글자가 달라 한 자리에서 둘 다 시도될 일이 없다.
     * 공백은 모두 BMP 글자이고 * 와 _ 는 대리 쌍의 가운데에 올 수 없어 UTF-16 단위로 봐도 파이썬과 같다.
     */
    public static List<Span> boldSpans(CharSequence body) {
        int[] star = closers(body, '*');
        int[] under = closers(body, '_');
        List<Span> out = new ArrayList<>();
        int n = body.length();
        int p = 0;
        while (p + 2 < n) {
            char c = body.charAt(p);
            if ((c == '*' || c == '_') && body.charAt(p + 1) == c && !isSpace(body.charAt(p + 2))) {
                int end = (c == '*' ? star : under)[p + 3];
                if (end >= 0) {
                    out.add(new Span(p + 2, end));
                    p = end + 2;
                    continue;
                }
            }
            p++;
        }
        return out;
    }

    /** i마다 i부터 줄바꿈을 넘지 않고 처음 나오는 닫는 표시(앞 글자가 공백이 아닌 mark 두 개)의 위치. 없으면 -1. 길이는 본문 길이 + 1이다. */
    private static int[] closers(CharSequence body, char mark) {
        int n = body.length();
        int[] next = new int[n + 1];
        next[n] = -1;
        for (int i = n - 1; i >= 0; i--) {
            char c = body.charAt(i);
            if (c == mark && i >= 1 && i + 1 < n && body.charAt(i + 1) == mark && !isSpace(body.charAt(i - 1))) {
                next[i] = i;
            } else if (c == '\n') {
                next[i] = -1;
            } else {
                next[i] = next[i + 1];
            }
        }
        return next;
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
