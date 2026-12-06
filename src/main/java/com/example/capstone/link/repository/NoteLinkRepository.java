package com.example.capstone.link.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import com.example.capstone.link.domain.NoteLink;

/** 연결 조회. 모두 토큰의 사용자 것으로만 좁힌다. */
public interface NoteLinkRepository extends JpaRepository<NoteLink, UUID> {
    List<NoteLink> findByUserIdOrderByCreatedAtAscIdAsc(UUID userId);
    Optional<NoteLink> findByIdAndUserId(UUID id, UUID userId);
    long countByUserId(UUID userId);
}
