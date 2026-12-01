package com.example.capstone.concept.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;
import com.example.capstone.candidate.dto.response.RecommendationResponse;

/**
 * 전체 그래프 v2. 노드는 최상위 주제, 연결(bridge)은 사용자가 답한 추천 하나다.
 * 수(topics·unassigned·summary)는 bridges를 {@code 500}개로 자르기 전의 전체를 센다.
 */
public record BridgeGraphResponse(
        @Schema(description = "최상위 주제 전부. 사이드바와 같은 sortOrder 순", requiredMode = Schema.RequiredMode.REQUIRED)
        List<Topic> topics,
        @Schema(description = "미분류(주제 없는 노트)의 수. 주제 id는 none", requiredMode = Schema.RequiredMode.REQUIRED)
        Counts unassigned,
        @Schema(description = "answeredAt 최신순, 같으면 id 순. 최대 500개", requiredMode = Schema.RequiredMode.REQUIRED)
        List<Bridge> bridges,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        Summary summary) {

    public record Topic(UUID id, String name,
            @Schema(description = "이 주제와 모든 하위 주제의 노트 수") long noteCount,
            @Schema(description = "한쪽 근거만 이 주제에 있는 연결 수") int crossCount,
            @Schema(description = "두 근거가 모두 이 주제에 있는 연결 수") int internalCount,
            @Schema(description = "crossCount + internalCount 가운데 status=confused인 수") int confusedCount) {
    }

    public record Counts(long noteCount, int crossCount, int internalCount, int confusedCount) {
    }

    public record Bridge(
            @Schema(description = "추천 id (Recommendation.id)") UUID id,
            @Schema(minimum = "1") int revision,
            @Schema(allowableValues = {"understood", "confused"}) String status,
            @Schema(description = "status를 정한 답의 시각 (understood는 최종 답, confused는 가장 최근 답)") Instant answeredAt,
            String conclusion,
            List<String> relatedKeywords,
            @Schema(description = "가장 새 결과를 낸 작업이 요청한 노트의 근거") Side a,
            @Schema(description = "다른 노트의 근거") Side b,
            @Schema(nullable = true, requiredMode = Schema.RequiredMode.REQUIRED) RecommendationResponse.ExternalKnowledge externalKnowledge,
            @Schema(description = "a.topic.id와 b.topic.id가 다르면 true") boolean crossTopic) {
    }

    public record Side(TopicRef topic, RecommendationResponse.Evidence evidence) {
    }

    /** 근거 노트가 지금 속한 최상위 주제. 미분류면 id는 none, name은 미분류. */
    public record TopicRef(@Schema(description = "주제 UUID 또는 none") String id, String name) {
    }

    public record Summary(int understood, int confused, int known, int evidenceLost) {
    }
}
