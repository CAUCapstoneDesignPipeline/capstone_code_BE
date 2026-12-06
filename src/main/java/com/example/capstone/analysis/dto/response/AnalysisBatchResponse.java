package com.example.capstone.analysis.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

/** 일괄 분석 접수 결과. accepted는 이번 요청으로 일괄 분석 작업이 새로 생긴 노트 수이고 0이어도 접수 성공이다. */
public record AnalysisBatchResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", description = "이번 요청으로 일괄 분석 작업이 새로 생긴 노트 수") int accepted,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "접수한 뒤의 진행 현황") AnalysisProgressResponse progress) { }
