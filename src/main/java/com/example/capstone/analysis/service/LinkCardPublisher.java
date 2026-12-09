package com.example.capstone.analysis.service;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import com.example.capstone.analysis.domain.LinkCard;

/** 연결형 카드의 저장. 실행 흐름이 부르고, 저장과 조회를 맡은 쪽이 구현한다. */
public interface LinkCardPublisher {
    /** 분석 작업 jobId의 결과로 카드를 게시한다. 카드의 a는 그 작업이 분석한 노트다. */
    void publish(UUID userId, UUID jobId, List<LinkCard> cards);

    /** 이 사용자가 이미 답한(받아들임·버림·고침) 연결형 카드의 쌍 지문. 실행 흐름이 후보에서 뺀다. */
    Set<String> answeredPairFingerprints(UUID userId);
}
