package com.example.capstone.mcp.lecture;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 강의 노트 제목·머리말·목차 형식. 노트 링크 문법은 docs `architecture/mcp-server-design.md`의 노트 링크 절을 따른다.
 * 앱은 노트 제목을 본문 위에 따로 보여 주므로 본문에는 `# 제목`을 넣지 않고 원본 파일명 줄부터 시작한다.
 */
public final class LectureNoteFormat {

    public static final String SOURCE_PREFIX = "> 원본:";
    public static final String INDEX_TITLE = "00 목차";
    public static final String NOTE_LINK_PREFIX = "capsnote:note/";

    private static final Pattern NUMBERED = Pattern.compile("^(\\d{1,3})(?:-(\\d{1,3}))?\\s+\\S.*$");

    private LectureNoteFormat() {
    }

    /** 단일 노트면 `03 주제`, 나눈 노트면 `03-1 주제`. */
    public static String title(int lecture, int part, int parts, String topic) {
        String number = "%02d".formatted(lecture);
        return parts > 1 ? number + "-" + part + " " + topic : number + " " + topic;
    }

    public static String body(String sourceFileName, String body) {
        String rest = body.strip();
        return SOURCE_PREFIX + " " + sourceFileName + "\n" + (rest.isEmpty() ? "" : "\n" + rest + "\n");
    }

    /** 제목 앞 강의 번호. 번호 형식이 아니거나 목차 노트면 -1. */
    public static int lectureNumber(String title) {
        if (INDEX_TITLE.equals(title)) {
            return -1;
        }
        Matcher matcher = NUMBERED.matcher(title);
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    public static boolean startsWithNumber(String topic) {
        return NUMBERED.matcher(topic.strip()).matches();
    }

    public static String link(String title, UUID id) {
        return "[" + title.replace("[", "\\[").replace("]", "\\]") + "](" + NOTE_LINK_PREFIX + id + ")";
    }

    public static String index(String subject, List<Entry> entries) {
        StringBuilder body = new StringBuilder("> [!NOTE]\n")
                .append("> ").append(subject).append(" 강의 노트 목록입니다. 강의 노트를 저장할 때 자동으로 다시 만들어지므로 ")
                .append("여기에 직접 쓴 내용은 남지 않습니다.\n\n");
        entries.stream().sorted(Comparator.comparing(Entry::sortKey))
                .forEach(entry -> body.append("- ").append(link(entry.title(), entry.id())).append('\n'));
        return body.toString();
    }

    public record Entry(UUID id, String title) {
        String sortKey() {
            Matcher matcher = NUMBERED.matcher(title);
            if (!matcher.matches()) {
                return "~" + title;
            }
            int part = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
            return "%03d-%03d %s".formatted(Integer.parseInt(matcher.group(1)), part, title);
        }
    }
}
