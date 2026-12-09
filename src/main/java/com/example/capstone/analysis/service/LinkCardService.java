package com.example.capstone.analysis.service;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.analysis.domain.LinkCard;
import com.example.capstone.analysis.repository.LinkRecommendationRepository;
import com.example.capstone.analysis.repository.LinkResultRepository;

/**
 * 연결형 카드의 저장({@link LinkCardPublisher}의 구현). 실행 흐름의 트랜잭션 안에서 부르면 그 트랜잭션에 들어가고, 밖에서 부르면 따로 커밋한다.
 * 게시한 카드는 기능 플래그 link_cards가 켜진 사용자에게만 추천 조회에 보인다(RecommendationService).
 */
@Service
public class LinkCardService implements LinkCardPublisher {
    private final LinkResultRepository results;
    private final LinkRecommendationRepository recommendations;

    public LinkCardService(LinkResultRepository results, LinkRecommendationRepository recommendations) {
        this.results = results;
        this.recommendations = recommendations;
    }

    @Override
    @Transactional
    public void publish(UUID userId, UUID jobId, List<LinkCard> cards) {
        results.publish(userId, jobId, cards);
    }

    /** 이해함·알고 있던 내용으로 답한 카드의 쌍 지문이다. 이해가 안 됨만 남긴 카드는 답 대기라 넣지 않는다(api/rules.md "연결형 카드"). */
    @Override
    @Transactional(readOnly = true)
    public Set<String> answeredPairFingerprints(UUID userId) {
        return recommendations.answeredPairFingerprints(userId);
    }
}
