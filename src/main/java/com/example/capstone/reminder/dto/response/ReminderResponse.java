package com.example.capstone.reminder.dto.response;

import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "표시 하나. 지금 노트의 키워드 하나와 그 키워드를 설명한 다른 주제의 예전 노트 하나. "
        + "startOffset·endOffset은 NoteReminders.noteVersion 시점 본문의 UTF-16 위치(end 미포함)이고 그 키워드가 처음 나온 곳이다")
public record ReminderResponse(
        @Schema(description = "지금 노트의 분석 결과에 저장된 키워드 이름 그대로", requiredMode = Schema.RequiredMode.REQUIRED)
        String keyword,
        @Schema(description = "정규화한 키. 그만 보기와 열람 기록에 그대로 보낸다", requiredMode = Schema.RequiredMode.REQUIRED)
        String keywordKey,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        int startOffset,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        int endOffset,
        @Schema(description = "noteVersion 본문의 startOffset~endOffset 글자 그대로", requiredMode = Schema.RequiredMode.REQUIRED)
        String surface,
        @Schema(description = "두 노트의 최상위 주제(과목)에 적힌 수강 학기를 견준 결과. earlier: 예전 과목의 학기가 앞이다. unknown: 같은 학기이거나 한쪽이라도 학기가 없다(학기를 적지 않은 주제, 미분류 노트)",
                allowableValues = {"earlier", "unknown"}, requiredMode = Schema.RequiredMode.REQUIRED)
        String timing,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        Source source) {

    @Schema(description = "예전 노트와 보여 줄 문장. 문장과 위치는 예전 노트의 성공한 가장 최근 분석이 본 본문(noteVersion) 기준이다")
    public record Source(
            @Schema(description = "예전 노트 id", requiredMode = Schema.RequiredMode.REQUIRED)
            UUID noteId,
            @Schema(description = "예전 노트 제목", requiredMode = Schema.RequiredMode.REQUIRED)
            String noteTitle,
            @Schema(description = "예전 노트의 최상위 주제. null이면 미분류", requiredMode = Schema.RequiredMode.REQUIRED, nullable = true)
            UUID topicId,
            @Schema(description = "그 최상위 주제의 이름. 미분류면 null", requiredMode = Schema.RequiredMode.REQUIRED, nullable = true)
            String topicName,
            @Schema(description = "예전 노트의 성공한 가장 최근 분석이 본 노트 version", requiredMode = Schema.RequiredMode.REQUIRED)
            int noteVersion,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
            int startOffset,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
            int endOffset,
            @Schema(description = "예전 노트 본문의 그 문장 글자 그대로. 예전 노트의 지금 본문에도 그대로 있다", requiredMode = Schema.RequiredMode.REQUIRED)
            String quote) {
    }
}
