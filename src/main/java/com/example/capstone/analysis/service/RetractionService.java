package com.example.capstone.analysis.service;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.analysis.repository.AnalysisWorkRepository;
import com.example.capstone.analysis.repository.RetractionRepository;

/**
 * 노트를 지워도 다른 노트의 분석은 남긴다(#269). 지울 노트가 요청한 작업을 물리고(그 작업의 답하지 않은 추천은 조회에서 빠진다),
 * 지울 노트의 개념을 거쳐 묶인 다른 노트의 개념을 푼다. 다시 분석하지 않는다. 그래프 revision은 올리지만 지울 노트가 입력에 없는
 * 대기·진행 중 작업은 그 때문에 대체되지 않는다.
 * {@link AnalysisInvalidationService#notesDeleted}가 노트 행을 지우기 전에 같은 트랜잭션에서 부른다.
 */
@Service
public class RetractionService {
    private final RetractionRepository repository;
    private final AnalysisWorkRepository work;
    public RetractionService(RetractionRepository repository,AnalysisWorkRepository work) { this.repository=repository;this.work=work; }

    /** 바뀐 것이 있으면 true. 호출하는 쪽이 사용자 행을 잠근 뒤에 부른다. */
    @Transactional
    public boolean retractFor(UUID user,List<UUID> notes) {
        int changed=0;
        for(int from=0;from<notes.size();from+=CHUNK) {
            List<UUID> chunk=notes.subList(from,Math.min(notes.size(),from+CHUNK));
            changed+=repository.markJobs(user,chunk)+repository.splitMerges(user,chunk);
        }
        if(changed>0) work.advanceGraphForRetraction(user);
        return changed>0;
    }
    /** 문장 하나에 묶는 노트 id 수. {@link AnalysisInvalidationService}의 묶음과 같다. */
    private static final int CHUNK=500;
}
