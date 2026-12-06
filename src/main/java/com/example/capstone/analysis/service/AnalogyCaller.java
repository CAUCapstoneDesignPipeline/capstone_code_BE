package com.example.capstone.analysis.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiOperation;

/**
 * 비슷한 개념 추천의 AI 호출 한 번. 추천 실행에서는 그 분석 작업의 단계 기록(analysis_stage)과 실행의 lease·더 새 작업의 성공·흐름 마감을 확인하고,
 * 한가할 때 채우기에서는 분석 작업에 양보할지만 확인한다. 어느 쪽도 AI를 격리(quarantine)하지 않는다. 돌려주는 응답은 스키마·참조 검사를 통과했고
 * meta가 AiPipelineConfiguration.accepts를 통과한 것이다.
 */
public interface AnalogyCaller {
    /** 요청의 context. stageExecutionId는 call이 다시 채운다. */
    ObjectNode context();
    /** key는 호출 안에서 단계를 구분하는 값이다(추천 실행에서는 stage_key가 "analogy:" + key다). */
    JsonNode call(String key, AiOperation operation, ObjectNode request, String profile);
}
