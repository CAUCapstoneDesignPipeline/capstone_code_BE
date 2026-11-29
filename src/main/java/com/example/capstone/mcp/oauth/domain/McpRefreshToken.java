package com.example.capstone.mcp.oauth.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** MCP 클라이언트의 refresh 토큰. 앱 로그인의 refresh_token과 섞이지 않게 따로 둔다. */
@Entity
@Table(name = "mcp_refresh_token")
public class McpRefreshToken {
    @Id
    private UUID id;
    @Column(name = "user_id", nullable = false)
    private UUID userId;
    @Column(name = "client_id", nullable = false, columnDefinition = "text")
    private String clientId;
    @Column(name = "grant_id")
    private UUID grantId;
    @Column(name = "family_id", nullable = false)
    private UUID familyId;
    @Column(name = "scope", nullable = false, columnDefinition = "text")
    private String scope;
    @Column(name = "token_hash", nullable = false, columnDefinition = "text")
    private String tokenHash;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @Column(name = "revoked_at")
    private Instant revokedAt;
    @Column(name = "replaced_by_id")
    private UUID replacedById;

    protected McpRefreshToken() {
    }

    public McpRefreshToken(UUID userId, String clientId, UUID grantId, UUID familyId, String scope, String tokenHash,
            Instant now, Instant expiresAt) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.clientId = clientId;
        this.grantId = grantId;
        this.familyId = familyId;
        this.scope = scope;
        this.tokenHash = tokenHash;
        this.createdAt = now;
        this.expiresAt = expiresAt;
    }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public String getClientId() { return clientId; }
    public UUID getGrantId() { return grantId; }
    public UUID getFamilyId() { return familyId; }
    public String getScope() { return scope; }
    public boolean wasReplaced() { return replacedById != null; }
    public boolean isUsable(Instant now) { return revokedAt == null && expiresAt.isAfter(now); }

    public void replaceWith(UUID nextId, Instant now) {
        this.revokedAt = now;
        this.replacedById = nextId;
    }
}
