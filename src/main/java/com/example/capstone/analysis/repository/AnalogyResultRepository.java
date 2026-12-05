package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;

/** 비슷한 개념 카드의 저장. 흐름은 이 두 메서드만 부른다. */
@Repository
public class AnalogyResultRepository {
    private final AnalysisStore db;

    public AnalogyResultRepository(AnalysisStore db) {
        this.db = db;
    }

    /**
     * 작업의 결과 게시와 같은 트랜잭션 안에서 부른다. 카드마다 analysis_result(kind=analogy)와 analysis_analogy,
     * analysis_analogy_item 행을 쓴다. 지문·주장·내용 해시와 recommendation_revision은 여기서 정한다.
     */
    public void publish(Work work, List<AnalogyCard> cards) {
        throw new UnsupportedOperationException("아직 구현되지 않았다");
    }

    /** 그 노트가 근거(a 또는 b)인 비슷한 개념 카드 가운데 최종 답이 없고 근거가 살아 있는 것의 수. 노트당 상한 3장을 볼 때 쓴다. */
    public int openCardCount(UUID userId, UUID noteId) {
        throw new UnsupportedOperationException("아직 구현되지 않았다");
    }
}
