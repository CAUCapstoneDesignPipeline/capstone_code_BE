package com.example.capstone.mcp.lecture;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.ObjectMapper;

import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.mcp.lecture.MarkdownChecker.Issue;
import com.example.capstone.note.dto.request.NoteCreateRequest;
import com.example.capstone.note.dto.request.NoteUpdateRequest;
import com.example.capstone.note.dto.response.NoteResponse;
import com.example.capstone.note.dto.response.NoteSummaryResponse;
import com.example.capstone.note.service.NoteService;
import com.example.capstone.topic.domain.Topic;
import com.example.capstone.topic.dto.response.TopicResponse;
import com.example.capstone.topic.service.TopicService;

/**
 * 강의 노트 여러 개와 과목 목차를 한 트랜잭션으로 저장한다. 검사 error가 있거나 제목이 겹치면 아무것도 저장하지 않는다.
 * 노트·주제 저장은 기존 NoteService·TopicService를 그대로 써서 제목 규칙, 사용자 잠금, 소유 확인을 같이 따른다.
 */
@Service
@ConditionalOnBooleanProperty("capstone.mcp.enabled")
public class LectureNoteService {

    public static final int MAX_NOTES = 30;
    public static final int MAX_LECTURE_NUMBER = 999;

    private final TopicService topics;
    private final NoteService notes;
    private final ObjectMapper mapper;

    public LectureNoteService(TopicService topics, NoteService notes, ObjectMapper mapper) {
        this.topics = topics;
        this.notes = notes;
        this.mapper = mapper;
    }

    public record Draft(String title, String body) {
    }

    /** topicId가 있으면 subject·parentTopicId는 쓰지 않는다. lectureNumber가 null이면 이어지는 번호를 고른다. */
    public record Request(String subject, UUID topicId, UUID parentTopicId, Integer lectureNumber, String sourceFileName,
            List<Draft> notes, boolean updateIndex, boolean dryRun) {
    }

    public record TopicResult(UUID id, String name, boolean created) {
    }

    public record NoteResult(UUID id, String title, Integer version, int bodyChars, List<Issue> issues) {
    }

    /** action: created, updated, unchanged, skipped. dryRun이면 저장하지 않고 할 일을 같은 값으로 알린다. */
    public record IndexResult(UUID id, String title, String action) {
    }

    public record Result(boolean saved, boolean dryRun, TopicResult topic, int lectureNumber, List<NoteResult> notes,
            IndexResult index, int errorCount, int warningCount) {
    }

    @Transactional
    public Result save(UUID userId, Request request) {
        String source = sourceFileName(request.sourceFileName());
        List<String> topicTitles = topicTitles(request.notes());

        TopicResult topic = resolveTopic(userId, request);
        List<NoteSummaryResponse> existing = topic.id() == null ? List.of()
                : notes.list(userId, topic.id().toString(), "title", null).notes();
        int lecture = request.lectureNumber() != null ? request.lectureNumber() : nextNumber(existing);
        if (lecture > MAX_LECTURE_NUMBER) {
            throw TextValidation.invalid("lectureNumber", "out_of_range", "강의 번호는 1부터 999까지입니다.");
        }

        List<String> titles = new ArrayList<>();
        for (int i = 0; i < topicTitles.size(); i++) {
            String title = LectureNoteFormat.title(lecture, i + 1, topicTitles.size(), topicTitles.get(i));
            titles.add(TextValidation.title(title, "notes[" + i + "].title", "제목", 200));
        }
        checkTitlesFree(existing, titles);

        List<NoteResult> planned = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        int errors = 0;
        int warnings = 0;
        for (int i = 0; i < titles.size(); i++) {
            String draft = request.notes().get(i).body() == null ? "" : request.notes().get(i).body();
            List<Issue> issues = new ArrayList<>(MarkdownChecker.check(draft, MarkdownChecker.Mode.BODY));
            if (draft.isBlank()) {
                issues.addFirst(new Issue(MarkdownChecker.Severity.ERROR, "empty_body", 0, "본문이 비어 있습니다.", ""));
            }
            String body = LectureNoteFormat.body(source, draft);
            bodies.add(body);
            planned.add(new NoteResult(null, titles.get(i), null, chars(body), List.copyOf(issues)));
            errors += (int) issues.stream().filter(issue -> issue.severity() == MarkdownChecker.Severity.ERROR).count();
            warnings += (int) issues.stream().filter(issue -> issue.severity() == MarkdownChecker.Severity.WARNING).count();
        }

        NoteSummaryResponse index = existing.stream()
                .filter(note -> LectureNoteFormat.INDEX_TITLE.equals(note.title())).findFirst().orElse(null);
        long numbered = existing.stream().filter(note -> LectureNoteFormat.lectureNumber(note.title()) >= 0).count()
                + titles.size();
        boolean writeIndex = request.updateIndex() && (index != null || numbered >= 2);

        if (errors > 0 || request.dryRun()) {
            String action = !writeIndex ? "skipped" : index == null ? "created" : "updated";
            return new Result(false, request.dryRun(), topic, lecture, planned,
                    new IndexResult(index == null ? null : index.id(), LectureNoteFormat.INDEX_TITLE, action),
                    errors, warnings);
        }

        if (topic.id() == null) {
            TopicResponse created = topics.create(userId, topic.name(), request.parentTopicId());
            topic = new TopicResult(created.id(), created.name(), true);
        }
        List<NoteResult> saved = new ArrayList<>();
        List<LectureNoteFormat.Entry> entries = new ArrayList<>();
        for (NoteSummaryResponse note : existing) {
            if (LectureNoteFormat.lectureNumber(note.title()) >= 0) {
                entries.add(new LectureNoteFormat.Entry(note.id(), note.title()));
            }
        }
        for (int i = 0; i < titles.size(); i++) {
            NoteResponse note = notes.create(userId, createRequest(titles.get(i), bodies.get(i), topic.id()));
            saved.add(new NoteResult(note.id(), note.title(), note.version(), chars(note.body()), planned.get(i).issues()));
            entries.add(new LectureNoteFormat.Entry(note.id(), note.title()));
        }
        IndexResult indexResult = writeIndex ? writeIndex(userId, topic, index, entries)
                : new IndexResult(index == null ? null : index.id(), LectureNoteFormat.INDEX_TITLE, "skipped");
        return new Result(true, false, topic, lecture, saved, indexResult, 0, warnings);
    }

    private IndexResult writeIndex(UUID userId, TopicResult topic, NoteSummaryResponse index,
            List<LectureNoteFormat.Entry> entries) {
        String body = LectureNoteFormat.index(topic.name(), entries);
        if (index == null) {
            NoteResponse created = notes.create(userId,
                    createRequest(LectureNoteFormat.INDEX_TITLE, body, topic.id()));
            return new IndexResult(created.id(), created.title(), "created");
        }
        NoteResponse current = notes.get(userId, index.id());
        if (current.body().equals(Normalizer.normalize(body, Normalizer.Form.NFC))) {
            return new IndexResult(current.id(), current.title(), "unchanged");
        }
        NoteResponse updated = notes.update(userId, current.id(),
                new NoteUpdateRequest(current.title(), body, current.version()));
        return new IndexResult(updated.id(), updated.title(), "updated");
    }

    private TopicResult resolveTopic(UUID userId, Request request) {
        if (request.topicId() != null) {
            Topic topic = topics.owned(userId, request.topicId());
            return new TopicResult(topic.getId(), topic.getName(), false);
        }
        if (request.subject() == null) {
            throw TextValidation.invalid("subject", "required", "과목 이름(subject)이나 topicId 중 하나는 있어야 합니다.");
        }
        String name = TextValidation.title(request.subject(), "subject", "과목 이름", 50);
        if (request.parentTopicId() != null) {
            topics.owned(userId, request.parentTopicId());
        }
        String key = key(name);
        for (TopicResponse topic : topics.list(userId).topics()) {
            if (Objects.equals(topic.parentId(), request.parentTopicId()) && key(topic.name()).equals(key)) {
                return new TopicResult(topic.id(), topic.name(), false);
            }
        }
        return new TopicResult(null, name, false);
    }

    private static void checkTitlesFree(List<NoteSummaryResponse> existing, List<String> titles) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < titles.size(); i++) {
            if (!seen.add(titles.get(i))) {
                throw TextValidation.invalid("notes[" + i + "].title", "duplicate", "같은 요청 안에 제목이 겹칩니다.");
            }
        }
        List<Map<String, Object>> taken = new ArrayList<>();
        for (NoteSummaryResponse note : existing) {
            if (titles.contains(note.title())) {
                taken.add(Map.of("id", note.id(), "title", note.title(), "version", note.version()));
            }
        }
        if (!taken.isEmpty()) {
            throw new ApiException(ErrorCode.NOTE_TITLE_TAKEN, "같은 주제에 같은 제목의 노트가 있습니다.",
                    Map.of("titles", taken.stream().map(note -> note.get("title")).toList(), "existing", taken));
        }
    }

    private static List<String> topicTitles(List<Draft> drafts) {
        if (drafts == null || drafts.isEmpty() || drafts.size() > MAX_NOTES) {
            throw TextValidation.invalid("notes", "out_of_range", "노트는 1개 이상 " + MAX_NOTES + "개 이하로 보내세요.");
        }
        List<String> titles = new ArrayList<>();
        for (int i = 0; i < drafts.size(); i++) {
            String field = "notes[" + i + "].title";
            String title = TextValidation.title(drafts.get(i).title(), field, "제목", 190);
            if (LectureNoteFormat.startsWithNumber(title)) {
                throw TextValidation.invalid(field, "number_prefix",
                        "제목에 강의 번호를 넣지 않습니다. 번호는 서버가 붙이니 lectureNumber로 보내세요.");
            }
            titles.add(title);
        }
        return titles;
    }

    private static String sourceFileName(String raw) {
        String value = raw == null ? "" : Normalizer.normalize(raw.strip(), Normalizer.Form.NFC);
        if (value.isEmpty()) {
            throw TextValidation.invalid("sourceFileName", "empty", "원본 강의자료 파일명을 보내세요.");
        }
        if (value.contains("\n") || value.contains("\r")) {
            throw TextValidation.invalid("sourceFileName", "invalid", "파일명은 한 줄이어야 합니다.");
        }
        if (value.codePointCount(0, value.length()) > 200) {
            throw TextValidation.invalid("sourceFileName", "too_long", "파일명은 200자 이하로 보내세요.");
        }
        return value;
    }

    private static int nextNumber(List<NoteSummaryResponse> existing) {
        return Math.max(0, existing.stream().mapToInt(note -> LectureNoteFormat.lectureNumber(note.title())).max()
                .orElse(0)) + 1;
    }

    /** NoteCreateRequest는 JSON 바인딩용 클래스라 MCP create_note와 같이 변환해서 만든다. */
    private NoteCreateRequest createRequest(String title, String body, UUID topicId) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("title", title);
        request.put("topicId", topicId);
        request.put("body", body);
        return mapper.convertValue(request, NoteCreateRequest.class);
    }

    private static String key(String name) {
        return Normalizer.normalize(name.strip(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static int chars(String text) {
        return text.codePointCount(0, text.length());
    }
}
