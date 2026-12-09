package com.example.capstone.analysis.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 개발자 대시보드의 분석 작업 상세. AI 요청·응답 원문, 결론·근거 문장은 넣지 않는다. */
public record DeveloperAnalysisJobResponse(UUID id, DeveloperAnalysisJobSummaryResponse.User user, UUID noteId, int noteVersion,
        String status, String lifecycleState, String failureCode, int attempt, Instant createdAt, Instant retractedAt,
        Instant startedAt, Instant finishedAt, Long durationMs, String extractor, Instant deadline, List<Stage> stages, List<Input> inputs,
        Results results, @JsonInclude(JsonInclude.Include.NON_NULL) Analogy analogy) {
    public record Stage(String stageKey, String operation, int attempts, long durationMs, boolean completed, Instant createdAt) {
    }

    public record Input(UUID noteId, Boolean factsCacheHit) {
    }

    public record Results(long total, long recommendable, Feedback feedback) {
    }

    /** 비슷한 개념 추천 흐름의 실행 기록. reason은 completed면 null로 보내고, 토큰은 알 수 없으면 필드를 뺀다. */
    public record Analogy(String status, String reason, int queries, int candidates, int attempts, int cards, long durationMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long inputTokens, @JsonInclude(JsonInclude.Include.NON_NULL) Long outputTokens,
            Feedback feedback) {
    }

    public record Feedback(long understood, long known, long confused) {
    }
}
