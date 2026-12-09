package com.example.capstone.candidate.dto.response;

import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 추천 카드. 작업 조회에서 evidenceA는 작업을 요청한 노트의 근거, evidenceB는 다른 노트의 근거다.
 * id는 주장(사용자 + 전제 근거 노트 + 정규화한 결론)으로 정해져, 같은 노트 쌍의 같은 결론이면 지문이 달라도 같다.
 * revision은 묶인 지문의 가장 큰 revision이며 근거가 바뀌면 오른다.
 * kind·analogy·link는 비슷한 개념 추천(docs #55)이나 연결형 카드(docs #92)가 이 사용자에게 켜져 있을 때만 오는 선택 필드다. 꺼져 있으면 필드가 아예 없다
 * (값이 없을 때 빠지는 것은 이 세 필드뿐이다. externalKnowledge는 계약대로 null로 온다).
 */
public record RecommendationResponse(UUID id,@Schema(minimum="1") int revision,
        @Schema(allowableValues={"current","stale","evidence_lost"},description="근거 문장이 모두 지금 본문에 있는 추천만 카드로 주므로 current다. 다른 값은 예전 응답과 맞추려고 남겼다") String freshness,
        Evidence evidenceA,Evidence evidenceB,
        @Schema(nullable=true,description="외부 지식이 없는 결과는 null") ExternalKnowledge externalKnowledge,
        String conclusion,List<String> relatedKeywords,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(allowableValues={"conclusion","analogy","link"},description="추천 종류. 비슷한 개념 추천이나 연결형 카드가 이 사용자에게 켜져 있을 때만 모든 카드에 온다. 필드가 없으면 conclusion이다") String kind,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description="kind=analogy인 카드에만 온다") Analogy analogy,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description="kind=link인 카드에만 온다") Link link) {
    /** 비슷한 개념 추천과 연결형 카드를 쓰지 않는 카드(kind·analogy·link 필드 없음). */
    public RecommendationResponse(UUID id,int revision,String freshness,Evidence evidenceA,Evidence evidenceB,ExternalKnowledge externalKnowledge,String conclusion,List<String> relatedKeywords) {
        this(id,revision,freshness,evidenceA,evidenceB,externalKnowledge,conclusion,relatedKeywords,null,null,null);
    }
    public record Evidence(UUID noteId,String noteTitle,int noteVersion,int startOffset,int endOffset,String quote) { }
    public record ExternalKnowledge(String summary,String sourceUrl) { }
    /**
     * 비슷한 개념 추천의 내용. A는 카드의 evidenceA와 같은 쪽이고, 카드의 A·B를 돌리면 이 안의 A·B도 함께 돈다.
     * mappings는 2~3개이며 첫 항목의 근거가 카드의 evidenceA·evidenceB다.
     */
    @Schema(name="RecommendationAnalogy")
    public record Analogy(@Schema(description="두 문단에 공통인 발상 한 문장. 카드의 conclusion과 같다") String idea,
            List<Mapping> mappings,String difference,List<String> headingPathA,List<String> headingPathB) {
        /** A·B를 서로 바꾼 것(카드의 A를 요청한 노트로 돌릴 때). */
        public Analogy flipped() {
            return new Analogy(idea,mappings.stream().map(Mapping::flipped).toList(),difference,headingPathB,headingPathA);
        }
    }
    /** 대응 항목 하나. 두 항목은 각자의 문단에서 같은 역할을 하고 근거는 그 문단의 원문 그대로다. */
    @Schema(name="RecommendationAnalogyMapping")
    public record Mapping(String itemA,String itemB,Evidence evidenceA,Evidence evidenceB) {
        public Mapping flipped() { return new Mapping(itemB,itemA,evidenceB,evidenceA); }
    }
    /**
     * 연결형 카드의 확인 결과(docs #92). 결론을 만든 것과 다른 모델이 본 판단이며 사실 확인이 아니다. 둘 다 카드를 막지 않는다.
     * 웹 출처는 카드의 externalKnowledge에 있다(첫 출처 하나).
     */
    @Schema(name="RecommendationLink")
    public record Link(@Schema(allowableValues={"derived","extended","hop"},nullable=true,requiredMode=Schema.RequiredMode.REQUIRED,
                    description="결론이 노트 문장에서 얼마나 멀리 갔는가. 확인 모델이 값을 주지 않았으면 null") String reach,
            @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="경고(conclusion_may_be_wrong·note_may_be_wrong). 없으면 빈 배열") List<String> warnings) { }
}
