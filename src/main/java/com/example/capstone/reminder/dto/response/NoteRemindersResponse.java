package com.example.capstone.reminder.dto.response;

import java.util.List;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "노트 하나의 \"전에 배운 내용\" 표시. 기능 플래그 reminder가 이 계정에 꺼져 있거나 아직 분석된 적이 없는 노트면 noteVersion이 null이고 items가 비어 있다")
public record NoteRemindersResponse(
        @Schema(description = "요청한 노트", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID noteId,
        @Schema(description = "이 노트의 성공한 가장 최근 분석이 본 노트 version. items의 위치가 이 version의 본문 기준이다. 분석된 적이 없거나 플래그가 꺼져 있으면 null",
                requiredMode = Schema.RequiredMode.REQUIRED, nullable = true)
        Integer noteVersion,
        @Schema(description = "표시할 키워드(최대 5개). 보여 줄 순서다", requiredMode = Schema.RequiredMode.REQUIRED)
        List<ReminderResponse> items) {

    public static NoteRemindersResponse empty(UUID noteId) {
        return new NoteRemindersResponse(noteId, null, List.of());
    }
}
