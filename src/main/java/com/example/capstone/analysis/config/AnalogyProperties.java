package com.example.capstone.analysis.config;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 비슷한 개념 추천 흐름(docs #55)의 BE 설정. 운영 배포 도구는 이 값을 넘기지 않으므로 모두 코드 기본값으로 동작하고,
 * 운영에서 켜고 끄는 수단은 DB의 analogy 플래그 하나다. profile은 분석에 필요한 profile 목록(AiPipelineConfiguration)과
 * 정책 지문에 넣지 않고 응답 meta는 AiPipelineConfiguration.accepts로만 확인한다.
 * queryLimit와 흐름 시간(flowLimit, 추천 전용 worker가 돌리기 시작할 때부터 센다)은 계약이 BE에 맡긴 시작값이다. flowLimit은 LLM 단계(가상 대응, 고르기, 대응 작성, 검사)가 쓰는 시간이라
 * 임베딩 차례를 기다린 시간과 임베딩 요청이 걸린 시간만큼 마감이 늦춰진다(docs #85). runLimit은 늦춰진 마감과 상관없이 돌기 시작한 때부터 센 실행 전체의 상한이고,
 * 넘으면 시간 초과(partial·TIMEOUT)로 끝낸다(카드가 없으면 한 번 대기로 되돌린다). 다시 도는 회차는 둘 다 새로 센다. 묶음 8개·후보 50개·시도 6번·카드 3장은
 * 계약의 상한이라 여기서 바꾸지 않는다. embeddingChars는 임베딩 요청 하나에 싣는 글자 수 합의 상한이다.
 * candidateLimit는 한 사용자의 견줄 후보 문단 수의 안전 상한이다. 넘으면 순위 계산이 worker를 오래 붙잡으므로 흐름을 INPUT_LIMIT으로 멈춘다.
 * idleRest는 한가할 때 채우기가 색인할 노트를 찾지 못했을 때 다음 조회까지 쉬는 시간이다(노트를 저장하면 깬다).
 * memoRetention이 지나도록 쓰지 않은 단계 결과 보관(analogy_memo) 행은 그때 조금씩 지운다.
 * requeueLimit는 살아 있다는 표시가 끊긴 추천 실행을 대기로 되돌리는 횟수의 상한이다. 넘으면 그 실행을 failed·INTERNAL로 닫는다.
 * heartbeat는 실행 중인 추천 실행의 살아 있다는 표시를 늘리는 간격이다(표시의 길이 60초보다 충분히 짧아야 한다).
 * rankSummary를 켜면 고르기 요청의 후보 글로 보관한 문단의 구조 요약을 쓴다(docs #90). 운영 배포 도구가 이 값을 넘기지 않으므로 운영에서는 코드 기본값이 곧 운영 값이다.
 */
@ConfigurationProperties("capstone.ai.analogy")
public record AnalogyProperties(
        @DefaultValue("analogy-segment-1") String segmentProfile,
        @DefaultValue("analogy-hypotheses-llm-1") String hypothesesProfile,
        @DefaultValue("analogy-rank-llm-1") String rankProfile,
        @DefaultValue("analogy-map-llm-1") String mapProfile,
        @DefaultValue("analogy-verify-llm-1") String verifyProfile,
        @DefaultValue("24") int queryLimit,
        @DefaultValue("300s") Duration flowLimit,
        @DefaultValue("30m") Duration runLimit,
        @DefaultValue("2000") int embeddingChars,
        @DefaultValue("10s") Duration readinessCache,
        @DefaultValue("3") int indexAttempts,
        @DefaultValue("20000") int candidateLimit,
        @DefaultValue("30s") Duration idleRest,
        @DefaultValue("30d") Duration memoRetention,
        @DefaultValue("3") int requeueLimit,
        @DefaultValue("10s") Duration heartbeat,
        @DefaultValue("false") boolean rankSummary) {
    public Set<String> profiles() { return Set.of(segmentProfile, hypothesesProfile, rankProfile, mapProfile, verifyProfile); }
    public int queries() { return Math.max(1, Math.min(queryLimit, 400)); }
    public int embeddingBudget() { return Math.max(1, Math.min(embeddingChars, 64_000)); }
    public int attempts() { return Math.max(1, Math.min(indexAttempts, 10)); }
    public int candidates() { return Math.max(1, candidateLimit); }
    /** 표시를 늘리는 간격. 1초에서 20초 사이로 둔다. */
    public Duration heartbeatInterval() {
        if(heartbeat==null || heartbeat.compareTo(Duration.ofSeconds(1))<0) return Duration.ofSeconds(1);
        return heartbeat.compareTo(Duration.ofSeconds(20))>0?Duration.ofSeconds(20):heartbeat;
    }
    public int requeues() { return Math.max(0, Math.min(requeueLimit, 20)); }
}
