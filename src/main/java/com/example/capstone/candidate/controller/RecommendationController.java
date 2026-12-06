package com.example.capstone.candidate.controller;

import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import com.example.capstone.candidate.dto.request.RecommendationFeedbackRequest;
import com.example.capstone.candidate.dto.response.RecommendationJobResponse;
import com.example.capstone.candidate.dto.response.RecommendationListResponse;
import com.example.capstone.candidate.service.RecommendationService;

@RestController
@Tag(name="추천")
@SecurityRequirement(name="bearerAuth")
public class RecommendationController {
    private final RecommendationService service;
    private final com.example.capstone.candidate.service.RecommendationChatService chat;
    public RecommendationController(RecommendationService service,com.example.capstone.candidate.service.RecommendationChatService chat) { this.service=service;this.chat=chat; }
    @Operation(summary="추천 작업 요청",description="노트의 현재 내용으로 추천 작업을 만들거나 끝나지 않은 같은 노트의 작업을 202로 줍니다. AI가 꺼져 있으면 503 AI_UNAVAILABLE입니다.")
    @PostMapping("/api/notes/{noteId}/recommendation-jobs")
    public ResponseEntity<RecommendationJobResponse> request(@AuthenticationPrincipal Jwt jwt,@PathVariable String noteId) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.request(user(jwt),InsightController.uuid(noteId)));
    }
    @Operation(summary="추천 작업 조회",description="pending이면 만드는 중, completed면 끝났습니다. completed의 outcome은 RECOMMENDED, NO_RECOMMENDATIONS, RECOMMENDATION_FAILED 중 하나입니다. 추천은 그 노트가 근거인 답할 수 있는 추천이며 최대 5개입니다. 비슷한 개념 추천이 이 계정에 켜져 있으면 그 뒤에 비슷한 개념 추천이 최대 3개 붙고 모든 카드에 kind가 옵니다. \"찾은 연결\"(connections_home)이 켜진 계정은 새 결론 추천을 검사 결과 순으로 설정한 장수(기본 1)만큼만 줍니다.")
    @GetMapping("/api/recommendation-jobs/{jobId}")
    public ResponseEntity<RecommendationJobResponse> get(@AuthenticationPrincipal Jwt jwt,@PathVariable String jobId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(user(jwt),InsightController.uuid(jobId)));
    }
    @Operation(summary="답할 수 있는 추천 목록",description="최종 답이 없고 근거가 온전한 추천 전체입니다. 같은 노트 쌍·같은 결론의 결과는 주장 하나로 묶어 셉니다. status는 pending(답 대기) 또는 confused(이해가 안 됨만 남김)입니다. 사이드바의 노트별 개수와 \"발견\" 목록이 씁니다. 최대 500개입니다. 비슷한 개념 추천이 이 계정에 켜져 있으면 kind=analogy인 추천도 같은 순서에 섞여 옵니다. \"찾은 연결\"(connections_home)이 켜진 계정에는 noteCardLimit과 새 결론 추천의 checkRank가 더해지며 목록의 순서는 그대로입니다.")
    @GetMapping("/api/recommendations")
    public ResponseEntity<RecommendationListResponse> list(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(user(jwt)));
    }
    @Operation(summary="추천 피드백",description="understood(이해함)는 시스템 그래프에 채택(새로 이해함)으로, known(알고 있던 내용)은 채택(이미 알던 지식)으로 기록합니다. confused(이해가 안 됨)는 그래프에 반영하지 않습니다. id는 주장 id이며 예전 응답의 지문 id도 받습니다. 답은 주장에 묶인 지문 전부에 적용됩니다. 근거가 온전한 결과가 없으면 409 RECOMMENDATION_STALE입니다. 노트 본문은 바꾸지 않습니다.")
    @PostMapping("/api/recommendations/{recommendationId}/feedback")
    public ResponseEntity<Void> feedback(@AuthenticationPrincipal Jwt jwt,@PathVariable String recommendationId,@RequestBody(required=false) JsonNode body) {
        service.feedback(user(jwt),InsightController.uuid(recommendationId),RecommendationFeedbackRequest.parse(body));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
    @Operation(summary="추천 챗봇",description="추천 카드를 배경 자료로 여러 턴 대화합니다. 응답은 SSE(start·delta·done·error)입니다. 대화는 저장하지 않으므로 지금까지의 messages를 모두 보냅니다. 연결을 끊으면 AI 호출도 멈춥니다.")
    @PostMapping("/api/recommendations/{recommendationId}/chat")
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.SseEmitter> chat(@AuthenticationPrincipal Jwt jwt,@PathVariable String recommendationId,@RequestBody(required=false) JsonNode body) {
        var emitter=chat.chat(user(jwt),InsightController.uuid(recommendationId),com.example.capstone.candidate.dto.request.RecommendationChatRequest.parse(body));
        // 프록시가 토큰 단위 응답을 모아 두지 않게 한다.
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering","no").body(emitter);
    }
    private static UUID user(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }
}
