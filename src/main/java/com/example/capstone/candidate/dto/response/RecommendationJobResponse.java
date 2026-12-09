package com.example.capstone.candidate.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 추천 작업. outcome은 completed일 때만 채운다(RECOMMENDED, NO_RECOMMENDATIONS, RECOMMENDATION_FAILED).
 * analogyStatus는 비슷한 개념 추천의 진행 상태(docs #69)로, 값이 없으면 필드가 아예 빠진다(이 필드만 그렇다. completedAt은 계약대로 null로 온다).
 * linkStatus는 연결형 카드 실행의 진행 상태(docs #92)이고 analogyStatus와 같은 규칙이다(값이 없으면 필드가 빠진다).
 */
public record RecommendationJobResponse(UUID id,UUID noteId,
        @Schema(allowableValues={"pending","completed"}) String status,
        @Schema(nullable=true,allowableValues={"RECOMMENDED","NO_RECOMMENDATIONS","RECOMMENDATION_FAILED"}) String outcome,
        List<RecommendationResponse> recommendations,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(allowableValues={"pending","completed"},description="비슷한 개념 추천의 진행 상태. pending이면 추천 실행이 기다리거나 돌고 있어 카드가 더 올 수 있고, completed면 끝났다(건너뜀·실패·버림 포함). 필드가 없으면 이 작업에 추천 실행이 없거나 그 기능이 이 사용자에게 꺼져 있거나 작업이 아직 끝나지 않았다") String analogyStatus,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(allowableValues={"pending","completed"},description="연결형 카드 실행의 진행 상태. 값과 필드가 없는 경우는 analogyStatus와 같은 규칙이며 link_cards 플래그와 그 작업의 연결형 카드 실행으로 정한다") String linkStatus,
        Instant createdAt,@Schema(nullable=true) Instant completedAt) {
    /** 비슷한 개념 추천의 진행 상태를 주지 않는 응답(analogyStatus 필드 없음). */
    public RecommendationJobResponse(UUID id,UUID noteId,String status,String outcome,List<RecommendationResponse> recommendations,Instant createdAt,Instant completedAt) {
        this(id,noteId,status,outcome,recommendations,null,null,createdAt,completedAt);
    }
    public RecommendationJobResponse withAnalogyStatus(String value) { return new RecommendationJobResponse(id,noteId,status,outcome,recommendations,value,linkStatus,createdAt,completedAt); }
    public RecommendationJobResponse withLinkStatus(String value) { return new RecommendationJobResponse(id,noteId,status,outcome,recommendations,analogyStatus,value,createdAt,completedAt); }
}
