package com.example.capstone.global.feature.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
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
        boolean graphV2SandEnabled,
        @Schema(description = "비슷한 개념 추천(기능 플래그 analogy)이 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "다른 값과 달리 계정에 따라 다르다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean analogyEnabled,
        @Schema(description = "전에 배운 내용 알림(기능 플래그 reminder)이 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "analogyEnabled처럼 계정에 따라 다르다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean reminderEnabled,
        @Schema(description = "\"찾은 연결\" 첫 화면(기능 플래그 connections_home)이 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "analogyEnabled처럼 계정에 따라 다르다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean connectionsHomeEnabled,
        @Schema(description = "폴더 연결(기능 플래그 folder_link)이 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "analogyEnabled처럼 계정에 따라 다르다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean folderLinkEnabled,
        @Schema(description = "로그인 튜토리얼(기능 플래그 login_tutorial)이 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "analogyEnabled처럼 계정에 따라 다르다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean loginTutorialEnabled,
        @Schema(description = "노트 안에서 찾기(기능 플래그 in_note_find)가 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "analogyEnabled처럼 계정에 따라 다르다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean inNoteFindEnabled,
        @Schema(description = "필기 변환(기능 플래그 convert_handwriting)이 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "analogyEnabled처럼 계정에 따라 다르다. 파일 변환 자체가 꺼진 서버(conversionEnabled 없음)에서는 true여도 변환을 시작할 수 없다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean convertHandwritingEnabled,
        @Schema(description = "이 서버에서 파일 변환을 시작할 수 있다. 서버 설정이 켜져 있고 저장소·한도·변환 엔진이 갖춰졌을 때만 true로 오고 "
                + "아니면 필드가 없다. 기능 플래그가 아니라 서버 설정이며 모든 계정에 같다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean conversionEnabled,
        @Schema(description = "연결형 카드(기능 플래그 link_cards)가 이 계정에 켜져 있다. 켜져 있을 때만 true로 오고 꺼져 있으면 필드가 없다. "
                + "analogyEnabled처럼 계정에 따라 다르다. 추천·그래프 응답의 kind=link 카드와 link 필드는 이 값이 true인 계정에만 온다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Boolean linkCardsEnabled) {
}
