package com.example.capstone.analysis.service;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.analysis.repository.AnalysisInvalidationRepository;
import com.example.capstone.user.repository.AppUserRepository;

@Service
public class AnalysisInvalidationService {
    private final AnalysisInvalidationRepository repository;
    private final AppUserRepository users;
    private final RetractionService retraction;
    public AnalysisInvalidationService(AnalysisInvalidationRepository repository,AppUserRepository users,RetractionService retraction) {
        this.repository=repository;this.users=users;this.retraction=retraction;
    }
    @Transactional public void policyChanged(UUID user) { users.lockById(user).orElseThrow();repository.policyChanged(user); }
    @Transactional public void noteChanged(UUID user,UUID note,boolean inputChanged) {
        users.lockById(user).orElseThrow();repository.invalidate(user,List.of(note),inputChanged);
        if(inputChanged) repository.evidenceChanged(user,note,false);
    }
    @Transactional public void noteDeleted(UUID user,UUID note) { notesDeleted(user,List.of(note)); }
    /**
     * 지울 노트들(모두 user의 것). 노트 행을 지우기 전에 같은 트랜잭션에서 부른다.
     * 노트가 입력에 든 대기·진행 작업과 노트가 요청한 작업을 끝내고, 그 노트를 인용한 결과를 근거 소실로 둔다.
     * 남는 작업 행에 딸린 그 노트의 글(스냅숏 본문, 그래프 항목, 아직 보내지 않은 외부 지식 요청)도 정리한다.
     */
    @Transactional public void notesDeleted(UUID user,List<UUID> notes) {
        users.lockById(user).orElseThrow();
        // 지울 노트의 그래프 항목이 남아 있을 때 물린 작업을 표시하고 그 노트를 거친 개념 합치기를 푼다(#269). 아래 정리는 지금 규칙 그대로다.
        retraction.retractFor(user,notes);
        for(int from=0;from<notes.size();from+=CHUNK) {
            List<UUID> chunk=notes.subList(from,Math.min(notes.size(),from+CHUNK));
            repository.invalidate(user,chunk,false);repository.requesterDeleted(user,chunk);repository.evidenceDeleted(user,chunk);
            repository.deletedNoteText(user,chunk);
        }
    }
    /** 한 문장에 묶는 노트 id 수. 연결 끊기처럼 노트가 많아도 바인드 변수 수가 커지지 않게 나눈다. */
    private static final int CHUNK=500;
    @Transactional public void newerAnalysisSucceeded(UUID user,UUID note,UUID job) { repository.supersededByNewerAnalysis(user,note,job); }
}
