package com.example.capstone.mcp.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncPromptSpecification;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;

import com.example.capstone.mcp.lecture.LectureGuide;
import com.example.capstone.mcp.lecture.LectureNoteService;
import com.example.capstone.mcp.lecture.MarkdownChecker;
import com.example.capstone.note.dto.response.NoteResponse;
import com.example.capstone.note.service.NoteService;

/** 강의자료 정리 흐름: 규칙 가이드, 마크다운 검사, 강의 노트 한꺼번에 저장, organize_lecture 프롬프트. */
@Component
@ConditionalOnBooleanProperty("capstone.mcp.enabled")
public class LectureTools {

    private static final String UUID_SCHEMA = "{\"type\":\"string\",\"format\":\"uuid\"}";
    private static final String ISSUES_SCHEMA = """
            {"type":"array","items":{"type":"object","properties":{
              "severity":{"type":"string","enum":["error","warning"]},
              "rule":{"type":"string"},
              "line":{"type":"integer"},
              "message":{"type":"string"},
              "excerpt":{"type":"string"}},
              "required":["severity","rule","line","message","excerpt"]}}
            """;

    private final LectureGuide guide;
    private final LectureNoteService lectures;
    private final NoteService notes;
    private final McpToolSupport support;

    public LectureTools(LectureGuide guide, LectureNoteService lectures, NoteService notes, McpToolSupport support) {
        this.guide = guide;
        this.lectures = lectures;
        this.notes = notes;
        this.support = support;
    }

    public SyncToolSpecification getWritingGuide() {
        String input = """
                {"type":"object","properties":{"kind":{"type":"string","enum":["lecture_notes"],"default":"lecture_notes"}},
                 "additionalProperties":false}
                """;
        String output = """
                {"type":"object","properties":{
                  "kind":{"type":"string"},
                  "guideVersion":{"type":"string"},
                  "guide":{"type":"string"}},
                 "required":["kind","guideVersion","guide"]}
                """;
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("get_writing_guide")
                .description("CAPSNOTE에 노트를 쓰는 규칙 전문을 돌려준다. 사용자가 강의자료·슬라이드·PDF를 CAPSNOTE에 정리해 달라고 하면 "
                        + "노트를 쓰기 전에 kind=lecture_notes로 먼저 부르고, 받은 규칙을 그대로 따른다.")
                .inputSchema(support.schema(input))
                .outputSchema(support.schema(output))
                .annotations(McpToolSupport.hints(true, false, true))
                .build();
        return support.tool(tool, call -> {
            String kind = call.arguments().optionalEnum("kind", List.of(LectureGuide.KIND), LectureGuide.KIND);
            return new Guide(kind, guide.version(), guide.text());
        });
    }

    public SyncToolSpecification checkNoteMarkdown() {
        String input = """
                {"type":"object","properties":{"body":{"type":"string","maxLength":1000000},"noteId":%s},
                 "additionalProperties":false}
                """.formatted(UUID_SCHEMA);
        String output = """
                {"type":"object","properties":{
                  "mode":{"type":"string","enum":["body","full_note"]},
                  "noteId":{"type":["string","null"],"format":"uuid"},
                  "errorCount":{"type":"integer"},
                  "warningCount":{"type":"integer"},
                  "issues":%s},
                 "required":["mode","noteId","errorCount","warningCount","issues"]}
                """.formatted(ISSUES_SCHEMA);
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("check_note_markdown")
                .description("노트 마크다운이 CAPSNOTE 작성 규칙(get_writing_guide)을 지키는지 검사한다. body와 noteId 중 하나만 준다. "
                        + "body는 저장하기 전 강의 노트 본문(원본 줄은 서버가 붙이므로 없이)으로 보고, noteId는 저장된 노트 전체를 본다. "
                        + "error는 고쳐야 하고 warning은 의도한 것이 아니면 고친다. 수식은 괄호·환경 짝까지만 보고 KaTeX 문법 전체를 보지는 않는다.")
                .inputSchema(support.schema(input))
                .outputSchema(support.schema(output))
                .annotations(McpToolSupport.hints(true, false, true))
                .build();
        return support.tool(tool, call -> {
            McpArguments args = call.arguments();
            boolean hasBody = args.has("body");
            boolean hasNote = args.has("noteId");
            if (hasBody == hasNote) {
                throw McpArguments.invalid(hasBody ? "noteId" : "body", hasBody ? "conflict" : "required");
            }
            if (hasBody) {
                String body = args.requiredString("body");
                return checked("body", null, MarkdownChecker.check(body, MarkdownChecker.Mode.BODY));
            }
            UUID noteId = args.requiredUuid("noteId");
            NoteResponse note = notes.get(call.userId(), noteId);
            return checked("full_note", noteId,
                    MarkdownChecker.check(note.body(), MarkdownChecker.Mode.FULL_NOTE));
        });
    }

    public SyncToolSpecification saveLectureNotes() {
        String input = """
                {"type":"object","properties":{
                  "subject":{"type":"string","minLength":1,"maxLength":50,"pattern":"^[^/]*$"},
                  "topicId":%1$s,
                  "parentTopicId":%1$s,
                  "lectureNumber":{"type":"integer","minimum":1,"maximum":999},
                  "sourceFileName":{"type":"string","minLength":1,"maxLength":200},
                  "notes":{"type":"array","minItems":1,"maxItems":%2$d,"items":{"type":"object","properties":{
                    "title":{"type":"string","minLength":1,"maxLength":190,"pattern":"^[^/]*$"},
                    "body":{"type":"string","maxLength":1000000}},
                    "required":["title","body"],"additionalProperties":false}},
                  "updateIndex":{"type":"boolean","default":true},
                  "dryRun":{"type":"boolean","default":false}},
                 "required":["sourceFileName","notes"],"additionalProperties":false}
                """.formatted(UUID_SCHEMA, LectureNoteService.MAX_NOTES);
        String output = """
                {"type":"object","properties":{
                  "saved":{"type":"boolean"},
                  "dryRun":{"type":"boolean"},
                  "topic":{"type":"object","properties":{
                    "id":{"type":["string","null"],"format":"uuid"},
                    "name":{"type":"string"},
                    "created":{"type":"boolean"}},"required":["id","name","created"]},
                  "lectureNumber":{"type":"integer"},
                  "notes":{"type":"array","items":{"type":"object","properties":{
                    "id":{"type":["string","null"],"format":"uuid"},
                    "title":{"type":"string"},
                    "version":{"type":["integer","null"]},
                    "bodyChars":{"type":"integer"},
                    "issues":%s},
                    "required":["id","title","version","bodyChars","issues"]}},
                  "index":{"type":"object","properties":{
                    "id":{"type":["string","null"],"format":"uuid"},
                    "title":{"type":"string"},
                    "action":{"type":"string","enum":["created","updated","unchanged","skipped"]}},
                    "required":["id","title","action"]},
                  "errorCount":{"type":"integer"},
                  "warningCount":{"type":"integer"}},
                 "required":["saved","dryRun","topic","lectureNumber","notes","index","errorCount","warningCount"]}
                """.formatted(ISSUES_SCHEMA);
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("save_lecture_notes")
                .description("강의자료 하나를 정리한 노트들을 과목 주제에 한꺼번에 저장한다. 쓰기 전에 get_writing_guide(lecture_notes) 규칙을 따른다. "
                        + "subject(과목 이름)로 같은 부모 아래 주제를 찾고 없으면 만든다. topicId를 주면 그 주제에 저장한다. "
                        + "제목은 서버가 '03 주제'(여러 개면 '03-1 주제')로 붙이므로 notes[].title에는 번호 없이 주제만 쓴다. "
                        + "lectureNumber를 생략하면 그 주제의 마지막 번호 다음을 쓴다. 본문 맨 위의 원본 파일명 줄도 서버가 붙인다. "
                        + "노트 제목이 본문 위에 따로 보이므로 본문에는 # 제목을 쓰지 않고 ##부터 쓴다. "
                        + "검사 error가 하나라도 있거나 같은 제목이 이미 있으면 아무것도 저장하지 않는다. "
                        + "먼저 dryRun: true로 제목과 검사 결과를 확인하고, error를 고친 뒤 저장한다. "
                        + "과목 노트가 2개 이상이 되면 '00 목차' 노트를 만들거나 다시 만든다. 추천 분석은 시작하지 않는다.")
                .inputSchema(support.schema(input))
                .outputSchema(support.schema(output))
                .annotations(McpToolSupport.hints(false, false, false))
                .build();
        return support.tool(tool, call -> {
            McpArguments args = call.arguments();
            List<LectureNoteService.Draft> drafts = new ArrayList<>();
            List<Map<String, Object>> items = args.requiredObjectList("notes", 1, LectureNoteService.MAX_NOTES,
                    Set.of("title", "body"));
            for (int i = 0; i < items.size(); i++) {
                McpArguments item = new McpArguments(items.get(i), Set.of("title", "body"));
                drafts.add(new LectureNoteService.Draft(field(item, "notes[" + i + "].title", "title"),
                        field(item, "notes[" + i + "].body", "body")));
            }
            LectureNoteService.Request request = new LectureNoteService.Request(
                    args.optionalString("subject", 50), args.optionalUuid("topicId"), args.optionalUuid("parentTopicId"),
                    args.optionalInteger("lectureNumber", 1, LectureNoteService.MAX_LECTURE_NUMBER),
                    args.requiredString("sourceFileName"), drafts, args.optionalBoolean("updateIndex", true),
                    args.optionalBoolean("dryRun", false));
            LectureNoteService.Result result = lectures.save(call.userId(), request);
            return result.errorCount() > 0 ? new McpToolSupport.Failure(result) : result;
        });
    }

    /** 사용자가 고르는 프롬프트. 규칙 전문과 진행 순서를 첫 메시지로 넣는다. */
    public SyncPromptSpecification organizeLecturePrompt() {
        McpSchema.Prompt prompt = new McpSchema.Prompt("organize_lecture", "강의자료를 CAPSNOTE에 정리",
                "첨부한 강의자료(PDF·슬라이드)를 CAPSNOTE 작성 규칙대로 정리해 과목 주제에 저장한다.",
                List.of(new McpSchema.PromptArgument("subject", "과목", "과목 이름. 비우면 강의자료 표지에서 찾는다.", false),
                        new McpSchema.PromptArgument("lectureNumber", "강의 번호", "몇 번째 강의인지. 비우면 이어지는 번호를 쓴다.", false)));
        return new SyncPromptSpecification(prompt, (context, request) -> {
            Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
            StringBuilder text = new StringBuilder("첨부한 강의자료를 CAPSNOTE에 정리해 줘.\n");
            Object subject = arguments.get("subject");
            if (subject != null && !subject.toString().isBlank()) {
                text.append("과목: ").append(subject.toString().strip()).append('\n');
            }
            Object number = arguments.get("lectureNumber");
            if (number != null && !number.toString().isBlank()) {
                text.append("강의 번호: ").append(number.toString().strip()).append('\n');
            }
            text.append("\n아래 규칙을 따른다 (guideVersion ").append(guide.version()).append(").\n\n").append(guide.text());
            return new McpSchema.GetPromptResult("강의자료를 CAPSNOTE에 정리",
                    List.of(new McpSchema.PromptMessage(McpSchema.Role.USER, new McpSchema.TextContent(text.toString()))));
        });
    }

    private static String field(McpArguments item, String path, String name) {
        try {
            return item.requiredString(name);
        } catch (com.example.capstone.global.exception.ApiException exception) {
            throw McpArguments.invalid(path, "required");
        }
    }

    private static Map<String, Object> checked(String mode, UUID noteId, List<MarkdownChecker.Issue> issues) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", mode);
        result.put("noteId", noteId);
        result.put("errorCount", issues.stream().filter(i -> i.severity() == MarkdownChecker.Severity.ERROR).count());
        result.put("warningCount", issues.stream().filter(i -> i.severity() == MarkdownChecker.Severity.WARNING).count());
        result.put("issues", issues);
        return result;
    }

    public record Guide(String kind, String guideVersion, String guide) {
    }
}
