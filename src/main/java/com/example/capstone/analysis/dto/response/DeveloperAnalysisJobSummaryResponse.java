package com.example.capstone.analysis.dto.response;

import java.time.Instant;
import java.util.UUID;

/** 개발자 대시보드의 분석 작업 한 줄. retractedAt은 물린 때(지운 노트가 입력에 든 작업이면 그 노트를 지운 때)이고 아니면 null이다. 노트 제목은 요청한 개발자 자신의 노트일 때만 주고 다른 사용자의 노트는 id만 준다(noteTitle null). */
public record DeveloperAnalysisJobSummaryResponse(UUID id, User user, UUID noteId, String noteTitle, int noteVersion, String status,
        String lifecycleState, String failureCode, int attempt, Instant createdAt, Instant retractedAt, Instant startedAt,
        Instant finishedAt, Long durationMs) {
    public record User(UUID id, String email) {
    }
}
