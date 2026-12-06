package com.example.capstone.note.service;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.note.repository.NoteLinkDeletionRepository;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 연결 끊기(rules.md "삭제와 탈퇴"). 기능 플래그와 무관하다. 확인 순서는 인증 → 입력 검증(notes) → 연결 소유이고,
 * 다른 사용자의 연결은 없는 것과 같게 404이며 아무것도 바꾸지 않는다.
 * keep이면 노트를 남기고 연결만 지운다(노트는 읽기 전용인 채 link_id만 빈다). delete이면 그 연결의 노트를 노트 삭제와 같은 규칙으로 지운 뒤 연결을 지운다.
 * 동기화가 만든 주제는 어느 쪽이든 남고, 진행 중이던 동기화는 연결 행과 함께 사라진다.
 */
@Service
public class NoteLinkDeletionService {
    public enum Notes { KEEP, DELETE }

    private final NoteLinkDeletionRepository links;
    private final NoteService notes;
    private final AppUserRepository users;

    public NoteLinkDeletionService(NoteLinkDeletionRepository links,NoteService notes,AppUserRepository users) {
        this.links=links; this.notes=notes; this.users=users;
    }

    /** notes 쿼리 값. 없거나 keep·delete가 아니면 400이다. */
    public static Notes notes(String raw) {
        if("keep".equals(raw)) return Notes.KEEP;
        if("delete".equals(raw)) return Notes.DELETE;
        throw TextValidation.invalid("notes","invalid","연결에서 온 노트를 남길지(keep) 지울지(delete) 고르세요.");
    }

    @Transactional
    public void delete(UUID userId,UUID linkId,String raw) {
        Notes choice=notes(raw);
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED,"로그인이 필요합니다."));
        links.lockOwned(userId,linkId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND,"연결을 찾을 수 없습니다."));
        if(choice==Notes.DELETE) notes.deleteLinked(userId,linkId);
        links.deleteOwned(userId,linkId);
    }
}
