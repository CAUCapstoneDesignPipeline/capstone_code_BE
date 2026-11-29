package com.example.capstone.mcp.oauth.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.example.capstone.mcp.oauth.domain.McpOAuthClient;

public interface McpOAuthClientRepository extends JpaRepository<McpOAuthClient, UUID> {
    Optional<McpOAuthClient> findByClientId(String clientId);
}
