package com.example.capstone.link.dto.response;

import java.time.Instant;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;

/** 연결 하나. lastSyncedAt은 필수이며 한 번도 끝내지 않았으면 null로 온다. */
public record NoteLinkResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
        @Schema(allowableValues = {"folder"}, requiredMode = Schema.RequiredMode.REQUIRED) String kind,
        @Schema(description = "사용자에게 보일 이름", requiredMode = Schema.RequiredMode.REQUIRED) String name,
        @Schema(description = "이 연결에서 온 노트 수", requiredMode = Schema.RequiredMode.REQUIRED) int noteCount,
        @Schema(description = "그 가운데 바깥에서 사라진 것으로 표시된 노트 수", requiredMode = Schema.RequiredMode.REQUIRED) int missingCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant createdAt,
        @Schema(description = "마지막으로 동기화를 끝낸 시각. 한 번도 끝내지 않았으면 null", types = {"string", "null"}, requiredMode = Schema.RequiredMode.REQUIRED)
        Instant lastSyncedAt) { }
