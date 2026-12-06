package com.example.capstone.link.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import com.example.capstone.note.domain.Note;

/**
 * 연결된 노트(출처 folder)의 동기화용 조회와 표시 변경. 모두 토큰의 사용자 것으로만 좁힌다.
 * 표시 변경은 JPQL 일괄 변경이라 노트의 version(@Version)을 올리지 않는다. 바뀌지 않은 파일을 다시 보내도 새 version이 생기지 않는다.
 */
public interface LinkedNoteRepository extends Repository<Note, UUID> {
    /** 경로로 찾은 노트의 id와 지난번 해시. */
    interface LinkedFile {
        UUID getId();
        String getExternalPath();
        String getExternalSha256();
    }

    @Query("""
            select n.id as id, n.externalPath as externalPath, n.externalSha256 as externalSha256 from Note n
            where n.userId = :userId and n.linkId = :linkId and n.externalPath in :paths
            """)
    List<LinkedFile> files(UUID userId, UUID linkId, Collection<String> paths);

    @Query("select count(n) from Note n where n.userId = :userId and n.linkId = :linkId")
    long countLinked(UUID userId, UUID linkId);

    /** 계정의 연결된 노트 수. 연결을 끊고 남긴 노트(link_id가 빈 노트)도 센다. */
    @Query("select count(n) from Note n where n.userId = :userId and n.source = 'folder'")
    long countFolder(UUID userId);

    /** 연결마다 [linkId, 노트 수, 사라짐 표시 수]. */
    @Query("""
            select n.linkId, count(n), sum(case when n.externalMissing = true then 1 else 0 end) from Note n
            where n.userId = :userId and n.linkId is not null group by n.linkId
            """)
    List<Object[]> counts(UUID userId);

    /** 이번 동기화에서 본 경로다. 사라짐 표시를 바로 푼다. 본문과 수정 시각은 그대로다(needs_body·skipped). */
    @Modifying(flushAutomatically = true)
    @Query("update Note n set n.externalSeenSeq = :seq, n.externalMissing = false where n.id = :id and n.userId = :userId")
    int seen(UUID userId, UUID id, int seq);

    /** 해시가 같아 본문은 그대로 두고 본 동기화 번호와 바깥 파일의 수정 시각만 적는다(unchanged). */
    @Modifying(flushAutomatically = true)
    @Query("""
            update Note n set n.externalSeenSeq = :seq, n.externalMissing = false, n.externalModifiedAt = :modifiedAt
            where n.id = :id and n.userId = :userId
            """)
    int unchanged(UUID userId, UUID id, int seq, Instant modifiedAt);

    /** 동기화를 끝낼 때 이번 동기화에서 경로가 한 번도 오지 않은 노트에 사라짐 표시를 붙인다. 노트는 지우지 않는다. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Note n set n.externalMissing = true
            where n.userId = :userId and n.linkId = :linkId and n.externalMissing = false
             and (n.externalSeenSeq is null or n.externalSeenSeq <> :seq)
            """)
    int markMissing(UUID userId, UUID linkId, int seq);
}
