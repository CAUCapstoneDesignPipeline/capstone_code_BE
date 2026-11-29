package com.example.capstone.analysis.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * "이해함"으로 받아들인 지식을 AI note-links 요청에 싣는다(#142). AI가 LinksRequest.accepted를 받는 버전일 때만 켠다.
 * 그 전의 AI는 모르는 필드를 400으로 거절하므로 기본은 꺼져 있다.
 */
@ConfigurationProperties("capstone.ai.accepted-knowledge")
public record AcceptedKnowledgeProperties(@DefaultValue("false") boolean enabled) {
}
