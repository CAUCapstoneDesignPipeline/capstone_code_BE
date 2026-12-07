package com.example.capstone.conversion.dto.response;

import java.time.Instant;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "이번 달 필기 변환 쪽 수. 한 달은 Asia/Seoul 기준 매달 1일 00:00에 바뀐다. 남은 쪽 수는 limitPages - usedPages - pendingPages이고 0보다 작으면 0으로 본다")
public record ConversionUsageResponse(
        @Schema(description = "이번 달에 필기의 길로 옮긴 쪽 수. 끝난 작업에서 옮기는 데 성공한 쪽만 센다", requiredMode = Schema.RequiredMode.REQUIRED)
        int usedPages,
        @Schema(description = "진행 중인 필기 변환 작업이 잡아 둔 쪽 수", requiredMode = Schema.RequiredMode.REQUIRED)
        int pendingPages,
        @Schema(description = "계정 하나가 한 달에 쓸 수 있는 쪽 수(서버 설정). 0이면 한도가 없다", requiredMode = Schema.RequiredMode.REQUIRED)
        int limitPages,
        @Schema(description = "다음 달이 시작하는 시각(Asia/Seoul 기준 1일 00:00을 UTC로 적은 값)", requiredMode = Schema.RequiredMode.REQUIRED)
        Instant resetAt,
        @Schema(description = "쪽 이미지를 받는 외부 모델 회사의 식별자. 서버가 필기 변환을 받을 수 있는 설정(변환이 켜져 있고 AI 서버 호출 설정과 식별자·쪽당 추정 비용·한 달 예산이 있음)일 때만 오고, 없으면 서버가 필기 변환 요청을 받지 않는 상태다")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String externalProvider) {
}
