package com.example.capstone.note.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

public record ExampleNotesResponse(
        @Schema(description = "이 계정에 지금 있는 예시 노트 수", requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", example = "12")
        int noteCount) { }
