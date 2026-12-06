package com.example.capstone.topic.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;
import com.example.capstone.global.validation.TextValidation;

/**
 * 주제 이름·색·수강 학기 변경. 보낸 값만 바꾸며 하나는 있어야 한다.
 * termYear와 term은 요청에 없는 것(Java null)과 null을 보낸 것(JSON null 노드)을 구분해야 해서 JsonNode로 받는다.
 */
public record TopicUpdateRequest(
        @Schema(description = "새 이름. NFC 정규화·trim 후 1~50 코드 포인트. / 금지, 같은 부모 안에서 중복 금지(대소문자 구분). 생략하면 바꾸지 않습니다.", example = "데이터베이스", minLength = 1, maxLength = 50, nullable = true)
        String name,
        @Schema(description = "새 색 칸 번호(1~24). 최상위 주제만 바꿀 수 있고 다른 주제가 쓰는 칸도 고를 수 있습니다. 생략하면 바꾸지 않습니다.", example = "7", minimum = "1", maximum = "24", nullable = true)
        Integer colorSlot,
        @Schema(implementation = Integer.class, description = "수강 학기의 연도(2000~2100). term과 함께 보냅니다. 최상위 주제만 바꿀 수 있습니다. 둘 다 null이면 수강 학기를 비우고, 둘 다 생략하면 바꾸지 않습니다.", example = "2025", minimum = "2000", maximum = "2100", nullable = true)
        JsonNode termYear,
        @Schema(implementation = String.class, description = "수강 학기. first 1학기, summer 여름, second 2학기, winter 겨울. termYear와 함께 보냅니다.", example = "second", allowableValues = {"first", "summer", "second", "winter"}, nullable = true)
        JsonNode term) {
    public TopicUpdateRequest(String name,Integer colorSlot) { this(name,colorSlot,null,null); }
    /** 요청에서 수강 학기를 바꾸라고 한 부분. 연도가 정수가 아니거나 학기가 글자가 아니면 그 값은 허용 밖이다. */
    public TermChange termChange() {
        Integer year=null;
        if(termYear!=null && !termYear.isNull()) {
            if(!termYear.isIntegralNumber()) throw TextValidation.invalid("termYear","invalid","연도는 2000년부터 2100년 사이의 정수로 입력하세요.");
            year=termYear.canConvertToInt()?termYear.intValue():(termYear.bigIntegerValue().signum()<0?Integer.MIN_VALUE:Integer.MAX_VALUE);
        }
        String text=null;
        if(term!=null && !term.isNull()) text=term.isString()?term.asString():term.toString();
        return new TermChange(termYear!=null,year,term!=null,text);
    }
}
