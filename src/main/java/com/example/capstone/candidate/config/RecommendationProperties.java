package com.example.capstone.candidate.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 추천 카드 장수 설정. "찾은 연결"(기능 플래그 connections_home)이 켜진 계정에만 적용한다.
 * 꺼진 계정은 늘 예전 상한(5장, 가장 새 것부터)이고 MCP 추천 도구와 외부 지식 대상도 이 값을 쓰지 않는다.
 * noteCardLimit은 노트 패널에 한 번에 보일 새 결론 추천 묶음의 수이고 1부터 5까지다. 기본값 1은 판정 실험(E4)에서 정했다.
 * 범위 밖의 값은 가까운 끝으로 맞춘다.
 */
@ConfigurationProperties("capstone.recommendation")
public record RecommendationProperties(@DefaultValue("1") int noteCardLimit) {
    public static final int MIN_CARDS=1;
    public static final int MAX_CARDS=5;
    public int cardLimit() { return Math.max(MIN_CARDS,Math.min(noteCardLimit,MAX_CARDS)); }
}
