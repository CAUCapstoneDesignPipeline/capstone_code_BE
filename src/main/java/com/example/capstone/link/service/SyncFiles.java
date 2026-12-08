package com.example.capstone.link.service;

import java.text.Normalizer;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.validation.TextValidation;

/**
 * 동기화 파일 보내기 요청의 읽기와 경로 규칙(#216). 서버는 경로를 파일 시스템 경로로 쓰지 않고 이름으로만 저장·비교한다.
 * <ul>
 *   <li>형식 검사(400, 요청 전체 미반영): NFC로 맞춘 뒤 '/'로 시작·끝, 빈 조각, '.'·'..' 조각, 역슬래시, 제어 문자, 1,024자 초과, 255자 초과 조각,
 *       폴더 단계가 한도(maxFolderDepth)를 넘는 경로, 한 요청 안의 같은 경로. 제어 문자에는 C0·C1 제어 문자, 줄·문단 구분자, 짝 없는 서로게이트,
 *       형식 문자(방향 덮어쓰기, 폭 없는 공백 등)가 든다. 형식 문자 가운데 이모지 조합과 일부 문자에 쓰는 ZWNJ(U+200C)·ZWJ(U+200D)만 받는다.</li>
 *   <li>파일만 넘기는 조건({@link #skipReason}): 점으로 시작하는 조각(hidden), 받는 확장자가 아님(unsupported_type),
 *       폴더 이름이 주제 이름 규칙(1~50자)에, 확장자를 뺀 파일 이름이 노트 제목 규칙(1~200자)에 맞지 않음(invalid_name).
 *       본문을 글로 저장할 수 없음({@link #storable}이 false, unsupported_type).</li>
 * </ul>
 */
public final class SyncFiles {
    public static final int MAX_PATH_CHARS = 1024;
    public static final int MAX_SEGMENT_CHARS = 255;
    public static final int MAX_TOPIC_NAME_CHARS = 50;
    public static final int MAX_TITLE_CHARS = 200;
    private static final List<String> EXTENSIONS = List.of(".markdown", ".md", ".txt");
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<String> FILE_FIELDS = Set.of("path", "modifiedAt", "sha256", "body");

    /** 파일 하나. body가 null이면 목록 확인만 한다. 경로와 본문은 NFC로 맞춘 값이다. */
    public record SyncFile(String path, Instant modifiedAt, String sha256, String body) {
        public List<String> folders() {
            String[] parts = path.split("/", -1);
            List<String> out = new ArrayList<>(parts.length - 1);
            for (int i = 0; i < parts.length - 1; i++) out.add(parts[i].trim());
            return out;
        }
        public String fileName() { return path.substring(path.lastIndexOf('/') + 1); }
        /** 확장자를 뺀 파일 이름(NFC, 앞뒤 공백 제거). 노트를 만들 때 제목으로 한 번 정한다. */
        public String title() {
            String name = fileName();
            String lower = name.toLowerCase(Locale.ROOT);
            for (String extension : EXTENSIONS) {
                if (lower.endsWith(extension)) return name.substring(0, name.length() - extension.length()).trim();
            }
            return name.trim();
        }
    }

    private SyncFiles() { }

    /**
     * 요청 본문을 읽는다. JSON 형식이 틀리면 400이고, 파일 수가 maxFiles를 넘으면 413(형식 검사보다 먼저)이다.
     * 400의 field는 files[순번].path처럼 그 파일의 필드를 가리킨다.
     */
    public static List<SyncFile> parse(JsonNode root, int maxFiles, int maxFolderDepth) {
        if (root == null || !root.isObject()) throw TextValidation.invalid("files", "invalid", "파일 목록을 보내세요.");
        for (String name : root.propertyNames()) {
            if (!"files".equals(name)) throw TextValidation.invalid(name, "unknown", "알 수 없는 필드가 있습니다.");
        }
        JsonNode files = root.get("files");
        if (files == null || !files.isArray() || files.isEmpty()) throw TextValidation.invalid("files", "invalid", "파일 목록을 보내세요.");
        if (files.size() > maxFiles) throw tooMuch();
        List<SyncFile> out = new ArrayList<>(files.size());
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < files.size(); i++) {
            JsonNode file = files.get(i);
            String at = "files[" + i + "]";
            if (!file.isObject()) throw TextValidation.invalid(at, "invalid", "파일 정보가 올바르지 않습니다.");
            for (String name : file.propertyNames()) {
                if (!FILE_FIELDS.contains(name)) throw TextValidation.invalid(at + "." + name, "unknown", "알 수 없는 필드가 있습니다.");
            }
            JsonNode rawPath = file.get("path");
            if (rawPath == null || !rawPath.isString()) throw invalidPath(at, "invalid");
            String path = Normalizer.normalize(rawPath.asString(), Normalizer.Form.NFC);
            String problem = pathProblem(path, maxFolderDepth);
            if (problem != null) throw invalidPath(at, problem);
            if (!seen.add(path)) throw invalidPath(at, "duplicate");
            Instant modifiedAt = instant(file.get("modifiedAt"), at + ".modifiedAt");
            JsonNode sha = file.get("sha256");
            if (sha == null || !sha.isString() || !SHA256.matcher(sha.asString()).matches()) {
                throw TextValidation.invalid(at + ".sha256", "invalid", "파일 해시가 올바르지 않습니다.");
            }
            JsonNode body = file.get("body");
            if (body != null && !body.isString()) throw TextValidation.invalid(at + ".body", "invalid", "파일 본문이 올바르지 않습니다.");
            out.add(new SyncFile(path, modifiedAt, sha.asString(),
                    body == null ? null : Normalizer.normalize(body.asString(), Normalizer.Form.NFC)));
        }
        return out;
    }

    /** NFC로 맞춘 경로의 형식 오류 이유. 맞으면 null. maxFolderDepth는 파일 이름 앞 폴더 조각 수의 상한이다. */
    static String pathProblem(String path, int maxFolderDepth) {
        if (path.isEmpty()) return "empty";
        if (path.codePointCount(0, path.length()) > MAX_PATH_CHARS) return "too_long";
        if (path.startsWith("/") || path.endsWith("/")) return "absolute";
        if (path.indexOf('\\') >= 0) return "backslash";
        if (path.codePoints().anyMatch(SyncFiles::forbidden)) return "control_character";
        String[] segments = path.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) return "empty_segment";
            if (segment.equals(".") || segment.equals("..")) return "dot_segment";
            if (segment.codePointCount(0, segment.length()) > MAX_SEGMENT_CHARS) return "segment_too_long";
        }
        if (segments.length - 1 > maxFolderDepth) return "too_deep";
        return null;
    }

    /** 경로에 쓸 수 없는 글자. 서버는 경로를 노트 제목·주제 이름·내보내기 이름으로 보이므로 보이지 않거나 표시를 바꾸는 글자를 막는다. */
    static boolean forbidden(int codePoint) {
        if (Character.isISOControl(codePoint)) return true;
        int type = Character.getType(codePoint);
        if (type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE) return true;
        return type == Character.FORMAT && codePoint != 0x200C && codePoint != 0x200D;
    }

    /** 노트로 받지 않고 넘길 이유(skipped). 받을 수 있으면 null. 본문 크기와 제목 충돌은 여기서 보지 않는다. */
    public static String skipReason(SyncFile file) {
        for (String segment : file.path().split("/", -1)) {
            if (segment.startsWith(".")) return "hidden";
        }
        String lower = file.fileName().toLowerCase(Locale.ROOT);
        if (EXTENSIONS.stream().noneMatch(lower::endsWith)) return "unsupported_type";
        for (String folder : file.folders()) {
            if (!fits(folder, MAX_TOPIC_NAME_CHARS)) return "invalid_name";
        }
        if (!fits(file.title(), MAX_TITLE_CHARS)) return "invalid_name";
        return null;
    }

    public static int chars(String text) { return text.codePointCount(0, text.length()); }

    /**
     * 본문을 노트 본문(PostgreSQL text)으로 저장할 수 있는지. U+0000이나 짝 없는 서로게이트가 있으면 false다.
     * UTF-16으로 저장된 파일을 UTF-8로 읽으면 글자마다 U+0000이 섞인다. 이런 파일은 글 파일로 읽지 못한 것으로 보고 그 파일만 넘긴다.
     */
    public static boolean storable(String body) {
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == 0) return false;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= body.length() || !Character.isLowSurrogate(body.charAt(i + 1))) return false;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean fits(String name, int max) {
        return !name.isEmpty() && !name.contains("/") && chars(name) <= max;
    }

    private static Instant instant(JsonNode value, String field) {
        if (value == null || !value.isString()) throw TextValidation.invalid(field, "invalid", "파일의 수정 시각이 올바르지 않습니다.");
        try {
            return OffsetDateTime.parse(value.asString(), DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeParseException invalid) {
            throw TextValidation.invalid(field, "invalid", "파일의 수정 시각이 올바르지 않습니다.");
        }
    }

    private static ApiException invalidPath(String at, String reason) {
        return TextValidation.invalid(at + ".path", reason, "파일 경로가 올바르지 않습니다. 연결한 폴더 안의 상대 경로를 '/'로 나눠 보내세요.");
    }

    public static ApiException tooMuch() {
        return new ApiException(ErrorCode.UPLOAD_LIMIT_EXCEEDED, "한 번에 보낼 수 있는 양을 넘었습니다.");
    }
}
