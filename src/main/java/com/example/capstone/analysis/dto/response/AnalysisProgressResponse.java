package com.example.capstone.analysis.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 분석 진행 현황. 모두 이 사용자의 노트 수이고 작업 수가 아니다. 노트 하나는 analyzed·running·waiting·failed·excluded 가운데
 * 많아야 한 곳에 들어가며 앞에 적은 것이 먼저다. 어디에도 들지 않은 노트는 아직 분석을 요청한 적이 없는 노트다.
 * 화면의 "N개 중 M개 분석함"은 M이 analyzedCount, N이 noteCount에서 excludedCount를 뺀 값이다.
 */
public record AnalysisProgressResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", description = "이 사용자의 노트 수. 연결된 노트와 예시 노트도 센다") int noteCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", description = "지금 본문이 분석된 노트 수. 지금 version을 본 성공한 분석 작업이 있는 노트이며 다시 분석하는 중이어도 센다") int analyzedCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", description = "분석 작업이 돌고 있는 노트 수") int runningCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", description = "차례를 기다리는 노트 수. 일괄 접수가 만든 작업도 센다") int waitingCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", description = "지금 본문에 대한 가장 최근 분석이 실패·시간 초과·취소로 끝난 노트 수") int failedCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0", description = "분석 대상이 아닌 노트 수. 본문이 비었거나(공백뿐 포함) 50,000자를 넘는 노트") int excludedCount) { }
