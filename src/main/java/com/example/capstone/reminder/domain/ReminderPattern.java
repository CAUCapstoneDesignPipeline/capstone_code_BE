package com.example.capstone.reminder.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 기준 설정의 정규식(파이썬 re 문법)을 같은 뜻의 Java 정규식으로 옮긴다. 설정을 읽을 때 한 번 옮기고, 옮길 수 없는 문법이면 그때 실패한다.
 * <ul>
 * <li>파이썬 re.IGNORECASE는 유니코드 기준이라 CASE_INSENSITIVE와 UNICODE_CASE를 함께 쓴다.</li>
 * <li>파이썬의 . 과 $ 는 \n만 줄 끝으로 보므로 UNIX_LINES를 쓴다.</li>
 * <li>파이썬의 \s는 str.isspace()의 글자, \d는 유니코드 숫자(Nd)라 그 글자 묶음으로 바꾼다.</li>
 * <li>정의 꼴 패턴의 {K}는 키워드(글자 그대로), {V}는 받침 없는 한글 음절 한 글자다.</li>
 * </ul>
 * 두 언어의 뜻이 다른 문법(\w, \b, 역참조, 이름 있는 묶음 등)은 받지 않는다. 기준 설정은 이것들을 쓰지 않는다.
 * <p>
 * 옮기기 전에 {@code \s*(?:G)?\s*}를 같은 글자열을 받는 {@code (?:\s*(?:G))?\s*}로 바꾼다({@link #untangle}). 정의 꼴 패턴은 키워드 뒤에
 * 이 모양이 이어져 있어, 키워드 뒤에 공백이 길게 이어지고 정의 꼴이 아닌 문장에서 되돌아가기가 공백 수의 세제곱으로 늘었다. 받는 글자열이 같으므로
 * 문장이 정의 꼴인지(find의 참·거짓)는 바꾸기 전과 같고, 설정 파일과 실험의 결과도 그대로다.
 */
public final class ReminderPattern {
    public static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNIX_LINES;
    /** str.isspace()의 글자를 글자 묶음 안에 넣을 모양으로 쓴 것. */
    private static final String SPACE_SET = "\\x{9}-\\x{D}\\x{1C}-\\x{20}\\x{85}\\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}";
    private static final String DIGIT_SET = "\\p{Nd}";
    /** 받침 없는 한글 음절(가, 개, 갸 ... 히) 399개. criteria.OPEN_SYLLABLES와 같다. */
    private static final String OPEN_SYLLABLES;

    static {
        StringBuilder text = new StringBuilder("[");
        for (int i = 0; i < 399; i++) {
            text.append((char) (0xAC00 + 28 * i));
        }
        OPEN_SYLLABLES = text.append(']').toString();
    }

    /** {K}를 기준으로 나눈 조각. 키워드를 넣을 때 조각 사이에 키워드를 글자 그대로 넣는다. */
    private final List<String> parts;
    private final Pattern plain;

    private ReminderPattern(List<String> parts) {
        this.parts = List.copyOf(parts);
        this.plain = parts.size() == 1 ? Pattern.compile(parts.getFirst(), FLAGS) : null;
    }

    /** 문장 제외 패턴(skip_patterns). {K}·{V}는 파이썬처럼 글자 그대로다. */
    public static ReminderPattern plain(String python) {
        return new ReminderPattern(List.of(translate(untangle(python), false, new ArrayList<>())));
    }

    /** 정의 꼴 패턴(definition_patterns). 시험 삼아 키워드 하나로 만들어 본다. */
    public static ReminderPattern definition(String python) {
        List<String> parts = new ArrayList<>();
        parts.add(translate(untangle(python), true, parts));
        ReminderPattern pattern = new ReminderPattern(parts);
        pattern.withKey("시험 key");
        return pattern;
    }

    public boolean find(CharSequence text) {
        if (plain == null) {
            throw new IllegalStateException("키워드가 필요한 패턴이다");
        }
        return plain.matcher(text).find();
    }

    /** {K}에 키워드를 넣은 패턴. */
    public Pattern withKey(String key) {
        if (plain != null) {
            return plain;
        }
        StringBuilder out = new StringBuilder(parts.getFirst());
        for (int i = 1; i < parts.size(); i++) {
            out.append(quote(key)).append(parts.get(i));
        }
        return Pattern.compile(out.toString(), FLAGS);
    }

    /** 글자 그대로 맞추는 모양. 글자 하나씩 이스케이프해 앞뒤 수량자나 묶음과 섞여도 파이썬 re.escape와 같은 뜻이 되게 한다. */
    static String quote(String key) {
        StringBuilder out = new StringBuilder();
        key.codePoints().forEach(c -> {
            if (c < 0x80 && !Character.isLetterOrDigit(c)) {
                out.append('\\');
            }
            out.appendCodePoint(c);
        });
        return out.toString();
    }

    /**
     * 파이썬 정규식 → Java 정규식. withKey가 true면 {K}에서 조각을 끊어 parts에 앞 조각을 넣고 마지막 조각을 돌려준다.
     */
    static String translate(String python, boolean withKey, List<String> parts) {
        StringBuilder out = new StringBuilder();
        boolean inClass = false;
        int classStart = -1;
        int i = 0;
        while (i < python.length()) {
            char c = python.charAt(i);
            if (c == '\\') {
                if (i + 1 >= python.length()) {
                    throw unsupported(python, "끝의 \\");
                }
                char e = python.charAt(i + 1);
                out.append(escape(python, e, inClass));
                i += 2;
                continue;
            }
            if (inClass) {
                if (c == ']' && i > classStart) {
                    inClass = false;
                    out.append(']');
                } else if (c == '[' || c == '&') {
                    out.append('\\').append(c);   // Java에서는 글자 묶음 안의 [ 와 && 가 특별하다
                } else {
                    out.append(c);
                }
                i++;
                continue;
            }
            if (c == '[') {
                inClass = true;
                out.append('[');
                i++;
                if (i < python.length() && python.charAt(i) == '^') {
                    out.append('^');
                    i++;
                }
                if (i < python.length() && python.charAt(i) == ']') {
                    throw unsupported(python, "] 로 시작하는 글자 묶음");
                }
                classStart = i;
                continue;
            }
            if (withKey && python.startsWith("{K}", i)) {
                parts.add(out.toString());
                out.setLength(0);
                i += 3;
                rejectQuantifierAfterPlaceholder(python, i);
                continue;
            }
            if (withKey && python.startsWith("{V}", i)) {
                out.append(OPEN_SYLLABLES);
                i += 3;
                continue;
            }
            if (c == '{') {
                int close = python.indexOf('}', i);
                String body = close < 0 ? null : python.substring(i + 1, close);
                if (body != null && body.matches("\\d+(,\\d*)?")) {
                    out.append('{').append(body).append('}');
                    i = close + 1;
                } else if (body != null && body.matches(",\\d+")) {
                    out.append("{0").append(body).append('}');
                    i = close + 1;
                } else {
                    out.append("\\{");   // 파이썬은 수량자가 아닌 { 를 글자로 본다
                    i++;
                }
                continue;
            }
            if (c == '}') {
                out.append("\\}");
                i++;
                continue;
            }
            if (c == '(' && python.startsWith("(?", i)) {
                String rest = python.substring(i);
                if (!rest.startsWith("(?:") && !rest.startsWith("(?=") && !rest.startsWith("(?!") && !rest.startsWith("(?<=")
                        && !rest.startsWith("(?<!")) {
                    throw unsupported(python, "(? 묶음");
                }
            }
            out.append(c);
            i++;
        }
        if (inClass) {
            throw unsupported(python, "닫히지 않은 글자 묶음");
        }
        String last = out.toString();
        try {
            Pattern.compile(String.join("x", parts) + (parts.isEmpty() ? "" : "x") + last, FLAGS);
        } catch (PatternSyntaxException exception) {
            throw new IllegalArgumentException("정규식을 옮길 수 없다: " + python, exception);
        }
        return last;
    }

    /**
     * 파이썬 정규식 안의 {@code \s*(?:G)?\s*}를 {@code (?:\s*(?:G))?\s*}로 바꾼다. 둘 다 받는 글자열은 "공백, 그 뒤에 G와 공백이 오거나 오지 않음"으로
     * 같다. 바꾼 뒤에는 앞의 공백을 G가 있을 때만 따로 읽으므로, 공백을 세 \s*에 나눠 주는 가짓수가 사라진다. 뒤의 \s*는 남겨 두어 이어진 같은 모양
     * ({@code \s*(?:P)?\s*(?:B)?\s*})도 차례로 바뀐다. 뒤의 \s*에 수량자가 더 붙었거나 G가 닫히지 않으면 바꾸지 않는다.
     */
    public static String untangle(String python) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < python.length()) {
            if (python.startsWith("\\s*(?:", i)) {
                int close = groupEnd(python, i + 3);
                int after = close + 1 + "?\\s*".length();
                if (close > 0 && python.startsWith("?\\s*", close + 1) && (after >= python.length() || "?*+{".indexOf(python.charAt(after)) < 0)) {
                    out.append("(?:\\s*").append(python, i + 3, close + 1).append(")?");
                    i = close + 2;   // 뒤의 \s*에서 다시 본다
                    continue;
                }
            }
            int next = token(python, i);
            out.append(python, i, next);
            i = next;
        }
        return out.toString();
    }

    /** open의 ( 와 짝인 ) 의 위치. 없으면 -1. */
    private static int groupEnd(String python, int open) {
        int depth = 0;
        int i = open;
        while (i < python.length()) {
            char c = python.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
            i = token(python, i);
        }
        return -1;
    }

    /** i에서 시작하는 낱말 하나(\ 와 그 뒤 글자, 글자 묶음 전체, 또는 글자 하나)의 끝. */
    private static int token(String python, int i) {
        char c = python.charAt(i);
        if (c == '\\') {
            return Math.min(i + 2, python.length());
        }
        if (c != '[') {
            return i + 1;
        }
        int j = i + 1;
        if (j < python.length() && python.charAt(j) == '^') {
            j++;
        }
        if (j < python.length() && python.charAt(j) == ']') {
            j++;   // 맨 앞의 ] 는 글자다(옮길 때 거절한다)
        }
        while (j < python.length() && python.charAt(j) != ']') {
            j += python.charAt(j) == '\\' ? 2 : 1;
        }
        return Math.min(j + 1, python.length());
    }

    private static String escape(String python, char e, boolean inClass) {
        switch (e) {
            case 's':
                return inClass ? SPACE_SET : "[" + SPACE_SET + "]";
            case 'S':
                if (inClass) {
                    throw unsupported(python, "글자 묶음 안의 \\S");
                }
                return "[^" + SPACE_SET + "]";
            case 'd':
                return DIGIT_SET;
            case 'D':
                if (inClass) {
                    throw unsupported(python, "글자 묶음 안의 \\D");
                }
                return "\\P{Nd}";
            case 'n':
            case 't':
            case 'r':
            case 'f':
                return "\\" + e;
            case 'v':
                return "\\x{B}";
            default:
                if (Character.isLetterOrDigit(e)) {
                    throw unsupported(python, "\\" + e);
                }
                return "\\" + e;
        }
    }

    private static void rejectQuantifierAfterPlaceholder(String python, int at) {
        if (at < python.length() && "?*+{".indexOf(python.charAt(at)) >= 0) {
            throw unsupported(python, "{K} 바로 뒤의 수량자");
        }
    }

    private static IllegalArgumentException unsupported(String python, String what) {
        return new IllegalArgumentException("기준 정규식에서 옮기지 않은 문법(" + what + "): " + python);
    }
}
