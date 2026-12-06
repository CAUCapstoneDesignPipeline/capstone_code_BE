package com.example.capstone.link.dto.response;

import java.time.Instant;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;

/** 시작한 동기화. id가 이어지는 요청의 syncId다. 앱은 limits에 맞춰 나눠 보낸다. */
public record NoteLinkSyncResponse(
        @Schema(description = "이어지는 요청의 syncId", requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID linkId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant startedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Limits limits) {
    /**
     * maxFolderDepth: 경로의 폴더 단계 수 상한(넘으면 400). maxNewTopicsPerRequest: 한 요청이 새로 만들 수 있는 주제 수(넘으면 413).
     * maxTopics: 동기화가 새 주제를 만들 때 계정의 주제 수 상한(넘게 되면 413).
     */
    public record Limits(int maxFilesPerRequest, int maxRequestBytes, int maxNotes, int maxBodyChars, int maxAnalyzableChars,
            int maxFolderDepth, int maxNewTopicsPerRequest, int maxTopics) { }
}
