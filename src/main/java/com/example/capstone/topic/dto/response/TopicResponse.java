package com.example.capstone.topic.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

public record TopicResponse(
        @Schema(description = "주제 UUID", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID id,
        @Schema(description = "부모 주제 UUID. 최상위 주제는 null입니다.", requiredMode = Schema.RequiredMode.REQUIRED, nullable = true)
        UUID parentId,
        @Schema(description = "정규화된 주제 이름", requiredMode = Schema.RequiredMode.REQUIRED, example = "데이터베이스")
        String name,
        @Schema(description = "같은 부모 안의 표시 순서. 부모마다 0부터 시작합니다.", requiredMode = Schema.RequiredMode.REQUIRED, example = "0")
        int sortOrder,
        @Schema(description = "이 주제에 바로 속한 본인 노트 개수 (하위 주제의 노트는 제외)", requiredMode = Schema.RequiredMode.REQUIRED, example = "0")
        long noteCount,
        @Schema(description = "주제 색 칸 번호(1~24). 최상위 주제만 값을 가지며 하위 주제는 null입니다. 최상위 주제가 null이면 24칸을 모두 쓰고 있거나 이 값이 생기기 전에 만든 주제입니다.", requiredMode = Schema.RequiredMode.REQUIRED, nullable = true, example = "3")
        Integer colorSlot,
        @Schema(description = "생성 시각 (RFC 3339 UTC)", requiredMode = Schema.RequiredMode.REQUIRED, example = "2026-10-02T00:00:00Z")
        Instant createdAt) { }
