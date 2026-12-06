package com.example.capstone.topic.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;

public record TopicNameRequest(
        @Schema(description = "필수. NFC 정규화·trim 후 1~50 코드 포인트. / 금지, 같은 부모 안에서 중복 금지(대소문자 구분).", requiredMode = Schema.RequiredMode.REQUIRED, example = "데이터베이스", minLength = 1, maxLength = 50)
        String name,
        @Schema(description = "생성 시에만 사용. 부모 주제 UUID이며 생략하거나 null이면 최상위에 만들고 빈 색 칸 가운데 가장 작은 번호를 줍니다.", nullable = true)
        UUID parentId,
        @Schema(description = "선택. 수강 학기의 연도(2000~2100). term과 함께 보내며 최상위 주제에만 보낼 수 있습니다. 둘 다 생략하거나 둘 다 null이면 수강 학기가 없는 주제입니다.", nullable = true, example = "2026", minimum = "2000", maximum = "2100")
        Integer termYear,
        @Schema(description = "선택. 수강 학기. first 1학기, summer 여름, second 2학기, winter 겨울. termYear와 함께 보냅니다.", nullable = true, example = "first", allowableValues = {"first", "summer", "second", "winter"})
        String term) {
    public TopicNameRequest(String name) { this(name,null,null,null); }
}
