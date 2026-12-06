package com.example.capstone.reminder.dto.request;

import java.util.Set;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.reminder.domain.ReminderEvent;

@Schema(example = "{\"noteId\":\"8a1d2f60-3c4b-4d8e-9f10-2b3c4d5e6f70\",\"sourceNoteId\":\"1c2d3e4f-5a6b-4c7d-8e9f-0a1b2c3d4e5f\","
        + "\"keywordKey\":\"캐시 메모리\",\"type\":\"opened\"}")
public record ReminderEventRequest(
        @Schema(description = "표시가 있던 노트", requiredMode = Schema.RequiredMode.REQUIRED) UUID noteId,
        @Schema(description = "예전 노트(Reminder.source.noteId)", requiredMode = Schema.RequiredMode.REQUIRED) UUID sourceNoteId,
        @Schema(description = "Reminder.keywordKey. 서버가 다시 정규화해 저장하며, 정규화한 뒤 1~200자여야 한다.",
                requiredMode = Schema.RequiredMode.REQUIRED, example = "캐시 메모리") String keywordKey,
        @Schema(description = "opened는 표시를 눌러 작은 창을 연 것, navigated는 \"노트 열기\"로 예전 노트로 간 것",
                allowableValues = {"opened", "navigated"}, requiredMode = Schema.RequiredMode.REQUIRED) String type) {
    private static final Set<String> TYPES = Set.of(ReminderEvent.OPENED, ReminderEvent.NAVIGATED);

    /** 필드가 없거나 형식이 맞지 않으면 noteId, sourceNoteId, keywordKey, type 순서로 먼저 걸린 것의 400이다. */
    public static ReminderEventRequest parse(String body, ObjectMapper mapper) {
        JsonNode value = ReminderJson.object(body, mapper);
        UUID noteId = uuid(value, "noteId");
        UUID sourceNoteId = uuid(value, "sourceNoteId");
        String keywordKey = ReminderDismissalRequest.keywordKey(value);
        JsonNode type = value.path("type");
        if (!type.isString() || !TYPES.contains(type.asString())) {
            throw TextValidation.invalid("type", "invalid", "type을 opened 또는 navigated로 보내세요.");
        }
        return new ReminderEventRequest(noteId, sourceNoteId, keywordKey, type.asString());
    }

    private static UUID uuid(JsonNode value, String field) {
        JsonNode raw = value.path(field);
        if (raw.isString()) {
            try {
                UUID id = UUID.fromString(raw.asString());
                if (id.toString().equalsIgnoreCase(raw.asString())) {
                    return id;
                }
            } catch (IllegalArgumentException invalid) {
                // 아래에서 입력 오류로 바꾼다.
            }
        }
        throw TextValidation.invalid(field, "invalid", field + "를 노트 id(UUID)로 보내세요.");
    }
}
