package com.example.capstone.reminder.dto.request;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.global.validation.TextValidation;

/**
 * 알림 요청 본문을 직접 읽는다. 기능이 꺼진 계정은 본문이 틀려도 404여야 해서, 컨트롤러가 플래그를 확인한 뒤에야 읽는다.
 */
final class ReminderJson {
    private ReminderJson() {
    }

    /** 비었거나 JSON이 아니거나 객체가 아니면 body의 입력 오류다. */
    static JsonNode object(String body, ObjectMapper mapper) {
        JsonNode value;
        try {
            value = body == null || body.isBlank() ? null : mapper.readTree(body);
        } catch (RuntimeException exception) {
            value = null;
        }
        if (value == null || !value.isObject()) {
            throw TextValidation.invalid("body", "invalid", "요청 본문을 JSON 객체로 보내세요.");
        }
        return value;
    }
}
