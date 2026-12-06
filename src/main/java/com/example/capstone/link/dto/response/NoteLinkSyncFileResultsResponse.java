package com.example.capstone.link.dto.response;

import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

/** 파일 보내기의 파일별 결과. 요청의 files와 같은 순서, 같은 개수다. */
public record NoteLinkSyncFileResultsResponse(List<Result> results) {
    public static final String CREATED = "created", UPDATED = "updated", UNCHANGED = "unchanged", NEEDS_BODY = "needs_body", SKIPPED = "skipped";

    public record Result(
            @Schema(description = "서버가 NFC로 맞춘 경로", requiredMode = Schema.RequiredMode.REQUIRED) String path,
            @Schema(allowableValues = {CREATED, UPDATED, UNCHANGED, NEEDS_BODY, SKIPPED}, requiredMode = Schema.RequiredMode.REQUIRED) String status,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description = "그 경로의 노트. created·updated·unchanged에 오고, skipped는 이미 노트가 있던 경로일 때만 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            UUID noteId,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(allowableValues = {"unsupported_type", "hidden", "invalid_name", "title_conflict", "too_large"}, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            String reason,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description = "노트로는 들어왔지만 분석 대상이 아닐 때만 true로 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            Boolean tooLongToAnalyze) {
        public static Result of(String path, String status, UUID noteId) { return new Result(path, status, noteId, null, null); }
        public static Result skipped(String path, String reason, UUID noteId) { return new Result(path, SKIPPED, noteId, reason, null); }
    }
}
