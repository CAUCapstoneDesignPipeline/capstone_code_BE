package com.example.capstone.note.service;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** 내보내기 폴더·파일 이름을 고치는 규칙(api/rules.md "내보내기"). */
public final class ExportNames {
    private static final String FORBIDDEN = "/\\:*?\"<>|";
    private static final Set<String> RESERVED = reserved();

    private ExportNames() { }

    /** 확장자를 붙이기 전의 이름을 규칙 순서대로 고친다. 결과는 비어 있지 않고 '/'를 담지 않는다. */
    public static String clean(String raw) {
        StringBuilder name = new StringBuilder(raw.length());
        raw.codePoints().forEach(cp -> name.appendCodePoint(
                FORBIDDEN.indexOf(cp) >= 0 || Character.isISOControl(cp) ? '_' : cp));
        int end = name.length();
        while (end > 0 && (name.charAt(end - 1) == '.' || name.charAt(end - 1) == ' ')) { end--; }
        name.setLength(end);
        if (name.isEmpty()) { return "_"; }
        return isReserved(name) ? "_" + name : name.toString();
    }

    private static boolean isReserved(CharSequence name) {
        int dot = 0;
        while (dot < name.length() && name.charAt(dot) != '.') { dot++; }
        int end = dot;
        while (end > 0 && name.charAt(end - 1) == ' ') { end--; }
        return RESERVED.contains(name.subSequence(0, end).toString().toUpperCase(Locale.ROOT));
    }

    private static Set<String> reserved() {
        Set<String> names = new HashSet<>(Set.of("CON", "PRN", "AUX", "NUL"));
        for (int i = 1; i <= 9; i++) { names.add("COM" + i); names.add("LPT" + i); }
        return Set.copyOf(names);
    }

    /** 한 폴더 안에서 이름이 겹치지 않게 번호를 붙여 나눠 준다. 대소문자만 다른 이름도 겹친 것으로 본다. */
    public static final class Folder {
        private final Set<String> used = new HashSet<>();

        /** name+extension이 비어 있으면 그대로, 겹치면 name 뒤에 " (1)"부터 붙인다. 확장자는 번호 뒤에 온다. */
        public String claim(String name, String extension) {
            String candidate = name + extension;
            for (int n = 1; !used.add(candidate.toLowerCase(Locale.ROOT)); n++) {
                candidate = name + " (" + n + ")" + extension;
            }
            return candidate;
        }
    }
}
