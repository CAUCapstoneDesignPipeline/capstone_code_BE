package com.example.capstone.reminder.repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.stereotype.Repository;
import com.example.capstone.reminder.domain.ReminderSense;

/**
 * 다른 뜻 판정(reminder_sense_decision, V30, docs #77). 판정 하나는 (사용자, 지금 노트, keywordKey, 예전 노트)에 딸리고 그 쌍에 판정은 하나다.
 * 모든 조회·쓰기는 한 사용자의 행으로 한정한다(user_id 조건). 문장·주제 이름·제목·통과 여부는 넣지 않는다. PostgreSQL 전용 SQL이다.
 */
@Repository
public class ReminderSenseDecisionRepository {
    private final EntityManager entityManager;

    public ReminderSenseDecisionRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /**
     * 그 사용자의 지금 노트 하나에 저장된 판정 전부(기본 키의 앞 두 열로 읽는다). 쓸 수 있는지(해시, 질문 판)는 부르는 쪽이
     * {@link ReminderSense#usable}로 가린다. 다른 사용자의 행은 읽지 않는다.
     */
    public List<ReminderSense.Decision> forNote(UUID user, UUID note) {
        Query query = entityManager.createNativeQuery("""
                select keyword_key,cast(source_note_id as text),sentence_sha256,prompt_version,sense,explains
                from reminder_sense_decision where user_id=:user and note_id=:note
                order by keyword_key,source_note_id
                """);
        query.setParameter("user", user);
        query.setParameter("note", note);
        return ((List<?>) query.getResultList()).stream().map(row -> {
            Object[] r = (Object[]) row;
            return new ReminderSense.Decision((String) r[0], (String) r[1], (String) r[2], (String) r[3], ((Number) r[4]).doubleValue(),
                    ((Number) r[5]).doubleValue());
        }).toList();
    }

    /**
     * 판정 하나를 넣거나 덮어쓴다(같은 쌍의 판정은 한 행). 두 노트가 그 사용자의 노트로 있을 때만 넣으므로 외래 키 오류가 나지 않는다. 쓴 행 수(0 또는 1).
     */
    public int save(UUID user, UUID note, String keywordKey, UUID sourceNote, String sentenceSha256, String promptVersion, String model, double sense,
            double explains) {
        Map<String, Object> p = new HashMap<>();
        p.put("user", user);
        p.put("note", note);
        p.put("key", keywordKey);
        p.put("source", sourceNote);
        p.put("sha", sentenceSha256);
        p.put("prompt", promptVersion);
        p.put("model", model);
        p.put("sense", sense);
        p.put("explains", explains);
        Query query = entityManager.createNativeQuery("""
                insert into reminder_sense_decision(user_id,note_id,keyword_key,source_note_id,sentence_sha256,prompt_version,model,sense,explains,decided_at)
                select n.user_id,n.id,:key,s.id,:sha,:prompt,:model,:sense,:explains,clock_timestamp()
                from note n join note s on s.user_id=n.user_id and s.id=:source where n.user_id=:user and n.id=:note
                on conflict(user_id,note_id,keyword_key,source_note_id) do update set sentence_sha256=excluded.sentence_sha256,
                 prompt_version=excluded.prompt_version,model=excluded.model,sense=excluded.sense,explains=excluded.explains,decided_at=excluded.decided_at
                """);
        p.forEach(query::setParameter);
        return query.executeUpdate();
    }
}
