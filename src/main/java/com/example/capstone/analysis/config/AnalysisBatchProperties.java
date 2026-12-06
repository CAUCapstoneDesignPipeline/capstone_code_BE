package com.example.capstone.analysis.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 일괄 분석 접수(docs #63)의 BE 설정. maxWaiting은 한 계정이 동시에 기다리게 둘 수 있는 일괄 작업(대기·진행) 수의 상한이다.
 * 넘는 노트는 접수하지 않고 넘긴다(accepted에 세지 않으며 오류가 아니다). 앞의 작업이 끝난 뒤 다시 보내면 대상이 된다.
 * worker 하나가 접수 뒤 24시간 안에 시작할 수 있는 양을 넘게 쌓아 두지 않고, 한 계정이 대기열과 선점 비용을 키우지 못하게 한다.
 * 1보다 작은 값은 1로 맞춘다.
 */
@ConfigurationProperties("capstone.ai.batch")
public record AnalysisBatchProperties(@DefaultValue("1000") int maxWaiting) {
    public int waiting() { return Math.max(1, maxWaiting); }
}
