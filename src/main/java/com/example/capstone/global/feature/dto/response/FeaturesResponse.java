package com.example.capstone.global.feature.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "로그인 사용자에게 보일 기능. 모르는 필드는 앱이 무시한다")
public record FeaturesResponse(
        @Schema(description = "전체 그래프 v2(기능 플래그 graph_v2). 기본 false", requiredMode = Schema.RequiredMode.REQUIRED)
        boolean graphV2Enabled,
        @Schema(description = "전체 그래프 v2의 다크 모드 3D 별 무리 배경(기능 플래그 graph_v2_starfield). graph_v2와 따로 켜고 끈다. 기본 false",
                requiredMode = Schema.RequiredMode.REQUIRED)
        boolean graphV2StarfieldEnabled,
        @Schema(description = "전체 그래프 v2의 라이트 모드 모래알 배경(기능 플래그 graph_v2_sand). graph_v2·graph_v2_starfield와 따로 켜고 끈다. 기본 false",
                requiredMode = Schema.RequiredMode.REQUIRED)
        boolean graphV2SandEnabled) {
}
