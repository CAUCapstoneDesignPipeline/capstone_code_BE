package com.example.capstone.note.repository;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import com.example.capstone.note.domain.Note;

/**
 * 연결 끊기(DELETE /note-links/{linkId})가 쓰는 note_link 행 잠금과 삭제. 표는 V23에 있고 엔티티는 두지 않았다.
 * 모든 조건에 user_id를 넣어 토큰의 사용자 것에만 닿는다.
 */
public interface NoteLinkDeletionRepository extends Repository<Note,UUID> {
    @Query(value="select l.id from note_link l where l.id = :linkId and l.user_id = :userId for update",nativeQuery=true)
    Optional<UUID> lockOwned(UUID userId,UUID linkId);
    /** 남긴 노트의 link_id는 FK(ON DELETE SET NULL (link_id))가 비운다. 출처와 바깥 경로는 남는다. */
    @Modifying(flushAutomatically=true,clearAutomatically=true)
    @Query(value="delete from note_link l where l.id = :linkId and l.user_id = :userId",nativeQuery=true)
    int deleteOwned(UUID userId,UUID linkId);
}
