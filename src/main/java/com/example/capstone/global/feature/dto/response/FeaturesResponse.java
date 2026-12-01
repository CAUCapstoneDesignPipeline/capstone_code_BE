package com.example.capstone.global.feature.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "로그인 사용자에게 보일 기능. 모르는 필드는 앱이 무시한다")
public record FeaturesResponse(
        @Schema(description = "전체 그래프 v2(기능 플래그 graph_v2). 기본 false", requiredMode = Schema.RequiredMode.REQUIRED)
        boolean graphV2Enabled) {
}
