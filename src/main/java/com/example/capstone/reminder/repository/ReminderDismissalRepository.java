package com.example.capstone.reminder.repository;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import com.example.capstone.reminder.domain.ReminderDismissal;

public interface ReminderDismissalRepository extends JpaRepository<ReminderDismissal, ReminderDismissal.Key> {
    /** 같은 키워드를 다시 넣어도 한 행이다(동시에 넣어도 같다). 새로 넣었으면 1, 이미 있었으면 0이다. */
    @Modifying
    @Query(value = "insert into reminder_dismissal (user_id, keyword_key) values (:userId, :keywordKey) "
            + "on conflict (user_id, keyword_key) do nothing", nativeQuery = true)
    int add(UUID userId, String keywordKey);

    /** 이 사용자가 그만 보기로 한 키워드 키 전부. 조회가 표시에서 뺄 키워드를 고를 때 쓴다. */
    @Query("select d.keywordKey from ReminderDismissal d where d.userId = :userId")
    List<String> keywordKeys(UUID userId);
}
