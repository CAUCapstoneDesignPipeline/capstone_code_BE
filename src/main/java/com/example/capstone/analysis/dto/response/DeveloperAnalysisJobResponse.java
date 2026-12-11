package com.example.capstone.analysis.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 개발자 대시보드의 분석 작업 상세. AI 요청·응답 원문과 근거 문장은 넣지 않는다.
 * cards(결론 앞 80자와 짝 노트 제목)는 요청한 개발자 자신의 노트일 때만 오고, 아니면 필드가 없다.
 */
public record DeveloperAnalysisJobResponse(UUID id, DeveloperAnalysisJobSummaryResponse.User user, UUID noteId, String noteTitle, int noteVersion,
        String status, String lifecycleState, String failureCode, int attempt, Instant createdAt, Instant retractedAt,
        Instant startedAt, Instant finishedAt, Long durationMs, String extractor, Instant deadline, List<Stage> stages, List<Input> inputs,
        Results results, @JsonInclude(JsonInclude.Include.NON_NULL) Analogy analogy, @JsonInclude(JsonInclude.Include.NON_NULL) Link link,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<Card> cards) {
    public record Stage(String stageKey, String operation, int attempts, long durationMs, boolean completed, Instant createdAt) {
    }

    public record Input(UUID noteId, Boolean factsCacheHit) {
    }

    public record Results(long total, long recommendable, Feedback feedback) {
    }

    /**
     * 비슷한 개념 추천 흐름의 실행 기록. reason은 completed면 null로 보내고, 토큰은 알 수 없으면 필드를 뺀다.
     * startedAt·finishedAt은 시작·끝나지 않았으면 null로 보낸다.
     */
    public record Analogy(String status, String reason, int queries, int candidates, int attempts, int cards, long durationMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long inputTokens, @JsonInclude(JsonInclude.Include.NON_NULL) Long outputTokens,
            Instant queuedAt, Instant startedAt, Instant finishedAt, Feedback feedback) {
    }

    /** 연결형 카드 실행 기록. reason은 queued·running·completed면 null로 보내고, 토큰은 알 수 없으면 필드를 뺀다. calls는 카드 만들기를 부른 시각이다. */
    public record Link(String status, String reason, Instant queuedAt, Instant startedAt, Instant finishedAt, int sentences, int candidates,
            int useful, int attempts, int cards, int held, int known, Map<String, Integer> heldReasons,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long inputTokens, @JsonInclude(JsonInclude.Include.NON_NULL) Long outputTokens,
            List<Instant> calls) {
    }

    /** 작업이 저장한 카드 한 장. kind는 conclusion·analogy·link이고 conclusion은 앞 80 코드 포인트다. */
    public record Card(String kind, String otherNoteTitle, String conclusion, Instant createdAt) {
    }

    public record Feedback(long understood, long known, long confused) {
    }
}
