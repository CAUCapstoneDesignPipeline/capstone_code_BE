package com.example.capstone.candidate.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.TopicRef;

/**
 * 사용자가 지금 답할 수 있는 추천 전체. 가장 새 결과가 새로 나온 순, 최대 500개.
 * noteCardLimit은 "찾은 연결"(connections_home)이 켜진 계정에만 오는 선택 필드다. 꺼져 있으면 필드가 없다.
 */
public record RecommendationListResponse(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) List<Item> recommendations,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(minimum="1",maximum="5",description="노트 패널에 한 번에 보일 새 결론 추천 묶음 수(같은 두 노트의 카드가 한 묶음). \"찾은 연결\"이 켜진 계정에만 오고 없으면 앱은 5를 쓴다") Integer noteCardLimit) {
    public RecommendationListResponse(List<Item> recommendations) { this(recommendations,null); }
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
            @Schema(minimum="0",description="같은 두 근거 노트에서 이미 최종 답(이해함·알고 있던 내용)을 받은 같은 종류의 다른 주장 수") int answeredSameNotes,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(allowableValues={"conclusion","analogy","link"},description="비슷한 개념 추천이나 연결형 카드가 이 사용자에게 켜져 있을 때만 모든 카드에 온다") String kind,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description="kind=analogy인 카드에만 온다") RecommendationResponse.Analogy analogy,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description="kind=link인 카드에만 온다") RecommendationResponse.Link link,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(minimum="0",description="\"찾은 연결\"이 켜진 계정의 새 결론 추천에만 온다(비슷한 개념 추천과 연결형 카드에는 없다). 목록의 새 결론 추천을 검사 결과 순으로 줄 세운 자리(0부터, 겹치지 않음)이며 작을수록 앞이다. 목록 자체의 순서는 그대로다") Integer checkRank) {
        public Item withAnsweredSameNotes(int count) {
            return new Item(id,revision,freshness,evidenceA,evidenceB,externalKnowledge,conclusion,relatedKeywords,status,topicA,topicB,createdAt,count,kind,analogy,link,checkRank);
        }
        public Item withCheckRank(int rank) {
            return new Item(id,revision,freshness,evidenceA,evidenceB,externalKnowledge,conclusion,relatedKeywords,status,topicA,topicB,createdAt,answeredSameNotes,kind,analogy,link,rank);
        }
        /** evidenceA가 이 노트가 되게 A·B를 돌린다(비슷한 개념 카드면 analogy 안의 A·B도 함께). 이미 이 노트가 A면 그대로다. */
        public Item anchoredTo(UUID note) {
            if(note.equals(evidenceA.noteId())) return this;
            return new Item(id,revision,freshness,evidenceB,evidenceA,externalKnowledge,conclusion,relatedKeywords,status,topicB,topicA,createdAt,answeredSameNotes,kind,analogy==null?null:analogy.flipped(),link,checkRank);
        }
        public RecommendationResponse card() {
            return new RecommendationResponse(id,revision,freshness,evidenceA,evidenceB,externalKnowledge,conclusion,relatedKeywords,kind,analogy,link);
        }
    }
}
