package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** 노트 삭제의 분석 정리(#269). 노트를 지우는 트랜잭션에서 {@link com.example.capstone.analysis.service.RetractionService}가 노트 행을 지우기 전에 부른다. */
@Repository
public class RetractionRepository {
    private final AnalysisStore db;
    public RetractionRepository(AnalysisStore db) { this.db=db; }

    /** 지울 노트(모두 user의 것)가 요청한 성공 작업을 물린 작업으로 표시하고 새로 물린 작업 수를 준다. */
    public int markJobs(UUID user,List<UUID> notes) {
        if(notes.isEmpty()) return 0;
        return db.write("""
          update analysis_job j set retracted_at=statement_timestamp()
          where j.user_id=:user and j.note_id in (:notes) and j.status='succeeded' and j.retracted_at is null
          """,Map.of("user",user,"notes",notes));
    }

    /**
     * 지울 노트의 개념을 거쳐 묶인 다른 노트의 개념을 푼다. 개념 합치기는 작업 안의 모든 노트 개념을 한데 놓고 묶으므로,
     * 지울 노트의 개념과 같은 뿌리(value.id)를 가진 다른 노트의 개념 항목은 그 노트를 거쳐 묶였을 수 있다.
     * 그런 항목은 뿌리를 노트마다 새 id(뿌리와 스냅숏으로 정한 UUID)로 바꾸고 aliases를 그 id 하나로 둔다. 같은 스냅숏의 관계 끝점도 같은 id로 바꾼다.
     * 같은 노트 안에서 같은 뿌리를 가진 개념은 계속 묶여 있고, 그 묶음 안의 노트 사이 합치기는 지울 노트를 거치지 않았어도 함께 풀린다.
     * 지울 노트의 그래프 항목은 아직 남아 있을 때 부른다(그 뒤에 {@link AnalysisInvalidationRepository#deletedNoteText}가 지운다). 바꾼 항목 수를 준다.
     */
    public int splitMerges(UUID user,List<UUID> notes) {
        return 0; // 2단계
    }
}
