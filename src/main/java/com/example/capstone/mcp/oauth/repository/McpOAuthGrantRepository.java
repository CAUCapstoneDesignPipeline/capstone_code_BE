package com.example.capstone.mcp.oauth.repository;

import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import com.example.capstone.mcp.oauth.domain.McpOAuthGrant;

public interface McpOAuthGrantRepository extends JpaRepository<McpOAuthGrant, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from McpOAuthGrant g where g.requestHash = :hash")
    Optional<McpOAuthGrant> lockByRequestHash(String hash);

    @Query("select g from McpOAuthGrant g where g.requestHash = :hash")
    Optional<McpOAuthGrant> findByRequestHash(String hash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from McpOAuthGrant g where g.codeHash = :hash")
    Optional<McpOAuthGrant> lockByCodeHash(String hash);
}
