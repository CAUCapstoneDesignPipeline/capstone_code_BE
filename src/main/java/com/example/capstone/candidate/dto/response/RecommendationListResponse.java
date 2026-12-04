package com.example.capstone.candidate.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.TopicRef;

/** 사용자가 지금 답할 수 있는 추천 전체. 가장 새 결과가 새로 나온 순, 최대 500개. */
public record RecommendationListResponse(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) List<Item> recommendations) {
    /**
     * 추천 카드(RecommendationResponse와 같은 필드) + 상태와 두 근거 노트의 최상위 주제.
     * evidenceA·evidenceB는 가장 새 결과의 전제 근거 노트 두 개이며, 그 결과를 낸 작업의 요청 노트가 근거면 그쪽이 evidenceA다. 근거 문장이 모두 지금 본문에 있는 추천만 오므로 freshness는 항상 current다.
     */
    public record Item(UUID id,@Schema(minimum="1") int revision,
            @Schema(allowableValues={"current"}) String freshness,
            RecommendationResponse.Evidence evidenceA,RecommendationResponse.Evidence evidenceB,
            @Schema(nullable=true,requiredMode=Schema.RequiredMode.REQUIRED) RecommendationResponse.ExternalKnowledge externalKnowledge,
            String conclusion,List<String> relatedKeywords,
            @Schema(allowableValues={"pending","confused"},description="pending은 아직 답하지 않음, confused는 이해가 안 됨만 남김") String status,
            @Schema(description="evidenceA 노트의 지금 최상위 주제") TopicRef topicA,
            @Schema(description="evidenceB 노트의 지금 최상위 주제") TopicRef topicB,
            @Schema(description="가장 새 결과가 나온 시각") Instant createdAt,
            @Schema(minimum="0",description="같은 두 근거 노트에서 이미 최종 답(이해함·알고 있던 내용)을 받은 다른 주장 수") int answeredSameNotes) {
        public Item withAnsweredSameNotes(int count) {
            return new Item(id,revision,freshness,evidenceA,evidenceB,externalKnowledge,conclusion,relatedKeywords,status,topicA,topicB,createdAt,count);
        }
        public RecommendationResponse card() {
            return new RecommendationResponse(id,revision,freshness,evidenceA,evidenceB,externalKnowledge,conclusion,relatedKeywords);
        }
    }
}
