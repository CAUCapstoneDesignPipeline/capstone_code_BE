package com.example.capstone.reminder.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.reminder.domain.ReminderKeyword;

@Schema(example = "{\"keywordKey\":\"캐시 메모리\"}")
public record ReminderDismissalRequest(
        @Schema(description = "그만 볼 키워드. Reminder.keywordKey를 그대로 보낸다. 서버가 NFC·공백 정리·소문자로 다시 정규화해 저장하며, 정규화한 뒤 1~200자여야 한다.",
                requiredMode = Schema.RequiredMode.REQUIRED, example = "캐시 메모리")
        String keywordKey) {

    /** 본문이 비었거나 JSON 객체가 아니거나 keywordKey가 문자열이 아니면, 또는 정규화한 키가 비었거나 200자를 넘으면 400이다. */
    public static ReminderDismissalRequest parse(String body, ObjectMapper mapper) {
        return new ReminderDismissalRequest(keywordKey(ReminderJson.object(body, mapper)));
    }

    static String keywordKey(JsonNode value) {
        JsonNode raw = value.path("keywordKey");
        if (!raw.isString()) {
            throw TextValidation.invalid("keywordKey", "invalid", "keywordKey를 문자열로 보내세요.");
        }
        String key = ReminderKeyword.normalize(raw.asString());
        if (key.isEmpty()) {
            throw TextValidation.invalid("keywordKey", "empty", "keywordKey를 입력하세요.");
        }
        if (key.codePointCount(0, key.length()) > ReminderKeyword.MAX_LENGTH) {
            throw TextValidation.invalid("keywordKey", "too_long", "keywordKey는 " + ReminderKeyword.MAX_LENGTH + "자 이하로 보내세요.");
        }
        return key;
    }
}
