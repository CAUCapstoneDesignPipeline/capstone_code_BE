package com.example.capstone.note.repository;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.Modifying;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import com.example.capstone.note.domain.Note;

public interface NoteRepository extends JpaRepository<Note,UUID> {
    @Modifying(flushAutomatically=true,clearAutomatically=true)
    @Query("update Note n set n.topicId = :topicId, n.updatedAt = :now where n.id = :id and n.userId = :userId")
    int move(UUID userId,UUID id,UUID topicId,Instant now);
    // PostgreSQL FOR UPDATE blocks FK key-share locks from concurrent evidence insertion.
    @Query(value="select n.* from note n where n.id = :id and n.user_id = :userId for update",nativeQuery=true)
    Optional<Note> lockForDelete(UUID userId,UUID id);
    /** 연결 하나에서 온 노트를 잠근다(연결 끊기의 delete). 사용자 범위 안에서만 고른다. */
    @Query(value="select n.id from note n where n.user_id = :userId and n.link_id = :linkId order by n.id for update",nativeQuery=true)
    List<UUID> lockLinked(UUID userId,UUID linkId);
    /** 사용자 userId의 노트 가운데 ids만 지운다. 분석 쪽 정리(AnalysisInvalidationService.notesDeleted)를 먼저 해야 한다. */
    @Modifying(flushAutomatically=true,clearAutomatically=true)
    @Query(value="delete from note n where n.user_id = :userId and n.id in (:ids)",nativeQuery=true)
    int deleteOwned(UUID userId,List<UUID> ids);
    /** 주제 topicId의 노트를 target(null이면 미분류)으로 옮길 때 제목이 겹치는 노트 제목. */
    @Query("""
            select n.title from Note n where n.userId = :userId and n.topicId = :topicId
            and exists(select 1 from Note u where u.userId = :userId and u.title = n.title
             and (u.topicId = :target or (:target is null and u.topicId is null)))
            order by n.title
            """)
    List<String> titleConflicts(UUID userId,UUID topicId,UUID target);
    @Modifying(flushAutomatically=true,clearAutomatically=true)
    @Query("update Note n set n.topicId = :target, n.updatedAt = :now where n.userId = :userId and n.topicId = :topicId")
    int reassignTopic(UUID userId,UUID topicId,UUID target,Instant now);
    long countByUserIdAndTopicId(UUID userId,UUID topicId);
    /** 예시 노트(example_set이 있는 노트). 모두 토큰의 사용자 것만 고른다. */
    boolean existsByUserIdAndExampleSetIsNotNull(UUID userId);
    long countByUserIdAndExampleSetIsNotNull(UUID userId);
    List<Note> findByUserIdAndExampleSetIsNotNullOrderByCreatedAtAscIdAsc(UUID userId);
    /** 내보내기 대상 노트의 경로 계산용 정보(본문 없음). includeLinked가 아니면 직접 쓴 노트만 고른다. */
    @Query("""
            select new com.example.capstone.note.repository.NoteExportRow(n.id,n.topicId,n.title,n.updatedAt)
            from Note n where n.userId = :userId and (:includeLinked = true or n.source = 'manual')
            """)
    List<NoteExportRow> exportRows(UUID userId,boolean includeLinked);
    /** 내보내기가 노트 하나씩 읽는 본문. 토큰의 사용자 것만 고른다. */
    @Query("select n.body from Note n where n.id = :id and n.userId = :userId")
    Optional<String> bodyOf(UUID userId,UUID id);
    Optional<Note> findByIdAndUserId(UUID id,UUID userId);
    boolean existsByIdAndUserId(UUID id,UUID userId);
    /** ids 가운데 이 사용자의 노트 수. 일괄 접수가 모두 내 노트인지 볼 때 쓴다. */
    long countByUserIdAndIdIn(UUID userId,java.util.Collection<UUID> ids);
    @Query("""
            select count(n) > 0 from Note n where n.userId = :userId and n.id <> :except
            and n.title = :title and (n.topicId = :topicId or (:topicId is null and n.topicId is null))
            """)
    boolean titleExists(UUID userId,UUID topicId,String title,UUID except);
    // PostgreSQL ILIKE supplies case-insensitive literal substring search; all inputs are bound.
    @Query(value="""
            select n.* from note n where n.user_id = :userId
            and (:allTopics = true or (:unassigned = true and n.topic_id is null) or n.topic_id = cast(:topicId as uuid))
            and (cast(:pattern as text) is null or n.title ilike cast(:pattern as text) escape chr(92)
                 or n.body ilike cast(:pattern as text) escape chr(92))
            order by case when :sort = 'title' then n.title end asc,
                     case when :sort = 'updated' then n.updated_at end desc, n.id
            """,nativeQuery=true)
    List<Note> list(UUID userId,boolean allTopics,boolean unassigned,UUID topicId,String pattern,String sort);
}
