package com.example.capstone.topic.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

/** 주제 이름·색 변경. 보낸 값만 바꾸며 둘 중 하나는 있어야 한다. */
public record TopicUpdateRequest(
        @Schema(description = "새 이름. NFC 정규화·trim 후 1~50 코드 포인트. / 금지, 같은 부모 안에서 중복 금지(대소문자 구분). 생략하면 바꾸지 않습니다.", example = "데이터베이스", minLength = 1, maxLength = 50, nullable = true)
        String name,
        @Schema(description = "새 색 칸 번호(1~24). 최상위 주제만 바꿀 수 있고 다른 주제가 쓰는 칸도 고를 수 있습니다. 생략하면 바꾸지 않습니다.", example = "7", minimum = "1", maximum = "24", nullable = true)
        Integer colorSlot) { }
