package com.example.capstone.reminder.repository;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import com.example.capstone.reminder.domain.ReminderEvent;

public interface ReminderEventRepository extends JpaRepository<ReminderEvent, UUID> {
    /**
     * 두 노트가 모두 이 사용자의 것일 때만 한 행을 넣고 1을 준다. 하나라도 아니면 아무것도 넣지 않고 0이다.
     * 어느 쪽이 아닌지는 가리지 않는다. 노트 행을 잠가(FOR KEY SHARE) 확인과 삽입 사이에 노트가 지워져도 외래 키 오류 없이 0이 된다.
     */
    @Modifying
    @Query(value = """
            insert into reminder_event (id, user_id, note_id, source_note_id, keyword_key, type)
            select :id, :userId, a.id, b.id, :keywordKey, :type
            from (select n.id from note n where n.id = :noteId and n.user_id = :userId for key share) a,
                 (select n.id from note n where n.id = :sourceNoteId and n.user_id = :userId for key share) b
            """, nativeQuery = true)
    int add(UUID id, UUID userId, UUID noteId, UUID sourceNoteId, String keywordKey, String type);
}
