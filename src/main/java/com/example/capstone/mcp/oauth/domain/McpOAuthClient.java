package com.example.capstone.mcp.oauth.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 동적 등록으로 만든 공개 클라이언트(비밀값 없음). */
@Entity
@Table(name = "mcp_oauth_client")
public class McpOAuthClient {
    @Id
    private UUID id;
    @Column(name = "client_id", nullable = false, columnDefinition = "text")
    private String clientId;
    @Column(name = "client_name", nullable = false, columnDefinition = "text")
    private String clientName;
    @Column(name = "redirect_uris", nullable = false, columnDefinition = "text")
    private String redirectUris;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected McpOAuthClient() {
    }

    public McpOAuthClient(String clientId, String clientName, String redirectUris, Instant now) {
        this.id = UUID.randomUUID();
        this.clientId = clientId;
        this.clientName = clientName;
        this.redirectUris = redirectUris;
        this.createdAt = now;
    }

    public String getClientId() { return clientId; }
    public String getClientName() { return clientName; }
    public String getRedirectUris() { return redirectUris; }
    public Instant getCreatedAt() { return createdAt; }
}
