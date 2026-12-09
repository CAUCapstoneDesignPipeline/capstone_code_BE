package com.example.capstone.analysis.config;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 연결형 카드 흐름(docs #92, api/rules.md "연결형 카드")의 BE 설정. 운영 배포 도구는 이 값을 넘기지 않으므로 모두 코드 기본값으로 동작하고,
 * 운영에서 켜고 끄는 수단은 DB의 link_cards 플래그 하나다. profile은 분석에 필요한 profile 목록(AiPipelineConfiguration)과 정책 지문에 넣지 않고
 * 응답 meta는 AiPipelineConfiguration.accepts로만 확인한다(비슷한 개념과 같다).
 * cardsPerNote는 노트당 답 대기 카드 수, pairLimit·pairsPerSentence·querySentences는 후보 찾기의 상한, neighbors·minCosine은 임베딩 근접 신호,
 * attemptLimit은 한 실행의 카드 만들기 호출 상한, dailyLimit은 사용자당 하루(한국 시간) 카드 만들기 호출 상한이다.
 * runLimit은 실행 하나가 돌 수 있는 시간, indexAttempts는 같은 본문의 문장 색인이 연속으로 실패하면 더 부르지 않는 횟수, requeueLimit은 표시가 끊긴 실행을 대기로 되돌리는 횟수다.
 */
@ConfigurationProperties("capstone.ai.link-cards")
public record LinkCardProperties(
        @DefaultValue("link-sentences-student-1") String sentencesProfile,
        @DefaultValue("link-screen-llm-1") String screenProfile,
        @DefaultValue("link-card-llm-1") String cardProfile,
        @DefaultValue("2") int cardsPerNote,
        @DefaultValue("60") int pairLimit,
        @DefaultValue("6") int pairsPerSentence,
        @DefaultValue("40") int querySentences,
        @DefaultValue("20") int neighbors,
        @DefaultValue("0.5") double minCosine,
        @DefaultValue("6") int attemptLimit,
        @DefaultValue("30") int dailyLimit,
        @DefaultValue("20m") Duration runLimit,
        @DefaultValue("3") int indexAttempts,
        @DefaultValue("3") int requeueLimit,
        @DefaultValue("10s") Duration heartbeat,
        @DefaultValue("10s") Duration readinessCache) {
    public Set<String> profiles() { return Set.of(sentencesProfile, screenProfile, cardProfile); }
    /** 노트당 카드 수. 실행 기록의 CHECK(0~3)를 넘지 않는다. */
    public int cards() { return Math.max(0, Math.min(cardsPerNote, 3)); }
    /** 선별 한 요청의 쌍 수 상한(계약 90). */
    public int pairs() { return Math.max(1, Math.min(pairLimit, 90)); }
    public int perSentence() { return Math.max(1, pairsPerSentence); }
    public int queries() { return Math.max(1, Math.min(querySentences, 400)); }
    public int neighborLimit() { return Math.max(1, neighbors); }
    public int attempts() { return Math.max(1, attemptLimit); }
    public int daily() { return Math.max(0, dailyLimit); }
    public int indexRetries() { return Math.max(1, Math.min(indexAttempts, 10)); }
    public int requeues() { return Math.max(0, Math.min(requeueLimit, 20)); }
    /** 표시를 늘리는 간격. 1초에서 20초 사이로 둔다. */
    public Duration heartbeatInterval() {
        if(heartbeat==null || heartbeat.compareTo(Duration.ofSeconds(1))<0) return Duration.ofSeconds(1);
        return heartbeat.compareTo(Duration.ofSeconds(20))>0?Duration.ofSeconds(20):heartbeat;
    }
}
