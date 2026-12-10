package com.example.capstone.analysis.dto.response;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * errorMessage는 실패한 작업의 failureCode로 고른 고정 한국어 문장이다. DB의 error_message 원문이나 예외 메시지는 쓰지 않는다.
 * 실패가 아니거나 failureCode가 없으면(옛 작업) 내보내지 않는다.
 */
public record AnalysisJobResponse(UUID id, UUID noteId, int noteVersion, String status,
        Instant createdAt, Instant startedAt, Instant finishedAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String lifecycleState,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Long inputRevision,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String failureCode,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String errorMessage) {
    static final String UNKNOWN_FAILURE = "분석하지 못했습니다. 잠시 뒤 다시 시도해 주세요.";
    private static final Map<String, String> FAILURE_MESSAGES = Map.ofEntries(
            Map.entry("TIMEOUT", "분석 시간이 초과되었습니다. 잠시 뒤 다시 시도해 주세요."),
            Map.entry("UNAVAILABLE", "AI 서비스를 잠시 사용할 수 없어 분석하지 못했습니다. 잠시 뒤 다시 시도해 주세요."),
            Map.entry("INVALID_RESPONSE", "AI 응답을 처리하지 못해 분석하지 못했습니다."),
            Map.entry("INPUT_LIMIT", "노트가 분석할 수 있는 크기를 넘었습니다."),
            Map.entry("PROFILE", "AI 서비스 설정 문제로 분석하지 못했습니다."),
            Map.entry("CONFIGURATION", "AI 서비스 설정 문제로 분석하지 못했습니다."),
            Map.entry("AUTHENTICATION", "AI 서비스 설정 문제로 분석하지 못했습니다."),
            Map.entry("INTERNAL", "분석 중 서버 오류가 발생했습니다."),
            Map.entry("CANCELLED", "분석이 취소되었습니다."),
            Map.entry("STALE_INPUT", "분석하는 동안 노트가 바뀌어 이 분석은 중단되었습니다."),
            Map.entry("LEGACY_WORK_NOT_RESUMABLE", "이전 버전에서 시작된 분석이라 이어서 하지 못했습니다."));

    public AnalysisJobResponse(UUID id, UUID noteId, int noteVersion, String status, Instant createdAt, Instant startedAt, Instant finishedAt,
            String lifecycleState, Long inputRevision, String failureCode) {
        this(id, noteId, noteVersion, status, createdAt, startedAt, finishedAt, lifecycleState, inputRevision, failureCode, errorMessage(status, failureCode));
    }
    public static AnalysisJobResponse from(com.example.capstone.analysis.domain.AnalysisJob job) {
        return new AnalysisJobResponse(job.getId(),job.getNoteId(),job.getNoteVersion(),job.getStatus(),job.getCreatedAt(),job.getStartedAt(),job.getFinishedAt(),job.getLifecycleState(),job.getInputRevision(),job.getFailureCode());
    }
    public static AnalysisJobResponse from(tools.jackson.databind.JsonNode job) {
        return new AnalysisJobResponse(UUID.fromString(job.path("id").asString()),UUID.fromString(job.path("note_id").asString()),job.path("note_version").asInt(),job.path("status").asString(),
                instant(job,"created_at"),instant(job,"started_at"),instant(job,"finished_at"),text(job,"lifecycle_state"),job.path("input_revision").isNull()?null:job.path("input_revision").asLong(),text(job,"failure_code"));
    }
    /** 대체됐지만 같은 노트로 이어 실행될 작업은 이어 실행이 접수될 때까지 대기로 보인다. */
    public AnalysisJobResponse continuing() {
        return new AnalysisJobResponse(id,noteId,noteVersion,"pending",createdAt,startedAt,null,lifecycleState,inputRevision,null);
    }
    /** 사용자에게 보일 실패 문장. 실패가 아니거나 failureCode가 없으면 null, 표에 없는 code는 일반 문장이다. */
    public static String errorMessage(String status, String failureCode) {
        if (!"failed".equals(status) || failureCode == null || failureCode.isBlank()) return null;
        return FAILURE_MESSAGES.getOrDefault(failureCode, UNKNOWN_FAILURE);
    }
    private static Instant instant(tools.jackson.databind.JsonNode node,String key) { return node.path(key).isNull()?null:Instant.parse(node.path(key).asString()); }
    private static String text(tools.jackson.databind.JsonNode node,String key) { return node.path(key).isNull()?null:node.path(key).asString(); }
}
