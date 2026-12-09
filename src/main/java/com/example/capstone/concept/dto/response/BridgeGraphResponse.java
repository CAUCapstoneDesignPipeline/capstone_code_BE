package com.example.capstone.concept.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import com.example.capstone.candidate.dto.response.RecommendationResponse;

/**
 * 전체 그래프 v2. 노드는 최상위 주제, 연결(bridge)은 사용자가 답한 추천 하나, pending은 답 대기 추천의 주제 쌍별 개수다.
 * 수(topics·unassigned·summary)는 bridges를 {@code 500}개로 자르기 전의 전체를 센다.
 */
public record BridgeGraphResponse(
        @Schema(description = "최상위 주제 전부. 사이드바와 같은 sortOrder 순", requiredMode = Schema.RequiredMode.REQUIRED)
        List<Topic> topics,
        @Schema(description = "미분류(주제 없는 노트)의 수. 주제 id는 none", requiredMode = Schema.RequiredMode.REQUIRED)
        Counts unassigned,
        @Schema(description = "answeredAt 최신순, 같으면 id 순. 최대 500개", requiredMode = Schema.RequiredMode.REQUIRED)
        List<Bridge> bridges,
        @Schema(description = "답 대기 추천의 주제 쌍별 개수. 결론은 주지 않는다. a.id <= b.id 순으로 묶고 정렬한다", requiredMode = Schema.RequiredMode.REQUIRED)
        List<Pending> pending,
        @Schema(description = "답 대기 추천의 노트 쌍별 개수. 결론은 주지 않는다. a.noteId <= b.noteId 순으로 묶고 정렬한다", requiredMode = Schema.RequiredMode.REQUIRED)
        List<PendingNotes> pendingNotes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        Summary summary) {

    public record Topic(UUID id, String name,
            @Schema(description = "이 주제와 모든 하위 주제의 노트 수") long noteCount,
            @Schema(description = "한쪽 근거만 이 주제에 있는 연결 수 (답한 연결만)") int crossCount,
            @Schema(description = "두 근거가 모두 이 주제에 있는 연결 수") int internalCount,
            @Schema(description = "crossCount + internalCount 가운데 status=confused인 수") int confusedCount) {
    }

    public record Counts(long noteCount, int crossCount, int internalCount, int confusedCount) {
    }

    public record Bridge(
            @Schema(description = "추천 id (Recommendation.id)") UUID id,
            @Schema(minimum = "1") int revision,
            @Schema(allowableValues = {"understood", "confused", "known"}) String status,
            @Schema(description = "status를 정한 답의 시각 (understood·known은 최종 답, confused는 가장 최근 답)") Instant answeredAt,
            String conclusion,
            List<String> relatedKeywords,
            @Schema(description = "전제 근거 노트 하나. 가장 새 결과를 낸 작업의 요청 노트가 근거면 그 노트") Side a,
            @Schema(description = "a와 다른 전제 근거 노트") Side b,
            @Schema(nullable = true, requiredMode = Schema.RequiredMode.REQUIRED) RecommendationResponse.ExternalKnowledge externalKnowledge,
            @Schema(description = "a.topic.id와 b.topic.id가 다르면 true") boolean crossTopic,
            @Schema(description = "근거 문장이 지금 노트 본문에 하나라도 없으면 true (근거 소실)") boolean evidenceLost,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(allowableValues = {"conclusion", "analogy", "link"}, description = "추천 종류. 비슷한 개념 추천이나 연결형 카드가 이 사용자에게 켜져 있을 때만 온다. 없으면 conclusion이다") String kind,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description = "kind=analogy인 연결에만 온다. A·B는 이 연결의 a·b와 같은 쪽이다") RecommendationResponse.Analogy analogy,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description = "kind=link인 연결에만 온다. 이때 externalKnowledge는 첫 웹 출처, relatedKeywords는 빈 배열이다") RecommendationResponse.Link link) {
    }

    /** 답 대기 추천이 이을 주제 쌍과 그 수. a.id와 b.id가 같으면 주제 안 연결이다 */
    public record Pending(TopicRef a, TopicRef b, @Schema(minimum = "1") int count,
            @Schema(description = "a.id와 b.id가 다르면 true") boolean crossTopic) {
    }

    /** 답 대기 추천이 이을 두 근거 노트와 그 수. 그래프가 주제를 펼쳐 노트 사이 선을 그릴 때 쓴다 */
    public record PendingNotes(NoteRef a, NoteRef b, @Schema(minimum = "1") int count) {
    }

    /** 근거 노트와 그 노트가 지금 속한 최상위 주제 */
    public record NoteRef(UUID noteId, String noteTitle, TopicRef topic) {
    }

    public record Side(TopicRef topic, RecommendationResponse.Evidence evidence) {
    }

    /** 근거 노트가 지금 속한 최상위 주제. 미분류면 id는 none, name은 미분류. */
    public record TopicRef(@Schema(description = "주제 UUID 또는 none") String id, String name) {
    }

    public record Summary(
            @Schema(description = "status=understood인 연결 수") int understood,
            @Schema(description = "status=confused인 연결 수") int confused,
            @Schema(description = "status=known인 연결 수") int known,
            @Schema(description = "근거 문장을 잃은 답한 추천 수. 그린 것(evidenceLost=true)과 근거 노트가 지워져 그리지 못한 것을 모두 센다") int evidenceLost,
            @Schema(description = "답 대기 추천 수 (pending의 count 합)") int pending) {
    }
}
