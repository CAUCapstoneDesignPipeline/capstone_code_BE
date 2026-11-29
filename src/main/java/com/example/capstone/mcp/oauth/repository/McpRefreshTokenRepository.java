package com.example.capstone.mcp.oauth.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import com.example.capstone.mcp.oauth.domain.McpRefreshToken;

public interface McpRefreshTokenRepository extends JpaRepository<McpRefreshToken, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from McpRefreshToken t where t.tokenHash = :hash")
    Optional<McpRefreshToken> lockByTokenHash(String hash);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update McpRefreshToken t set t.revokedAt = :now where t.familyId = :familyId and t.revokedAt is null")
    int revokeFamily(UUID familyId, Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update McpRefreshToken t set t.revokedAt = :now where t.grantId = :grantId and t.revokedAt is null")
    int revokeGrant(UUID grantId, Instant now);
}
