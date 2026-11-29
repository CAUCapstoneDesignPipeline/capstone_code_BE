package com.example.capstone.mcp.oauth.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 인가 요청 하나: 동의 대기 → 허용(코드 발급) 또는 거부 → 코드 교환. */
@Entity
@Table(name = "mcp_oauth_grant")
public class McpOAuthGrant {

    public enum Status { PENDING, APPROVED, DENIED, EXCHANGED }

    @Id
    private UUID id;
    @Column(name = "request_hash", nullable = false, columnDefinition = "text")
    private String requestHash;
    @Column(name = "client_id", nullable = false, columnDefinition = "text")
    private String clientId;
    @Column(name = "redirect_uri", nullable = false, columnDefinition = "text")
    private String redirectUri;
    @Column(name = "state", columnDefinition = "text")
    private String state;
    @Column(name = "code_challenge", nullable = false, columnDefinition = "text")
    private String codeChallenge;
    @Column(name = "requested_scope", nullable = false, columnDefinition = "text")
    private String requestedScope;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, columnDefinition = "text")
    private Status status;
    @Column(name = "user_id")
    private UUID userId;
    @Column(name = "granted_scope", columnDefinition = "text")
    private String grantedScope;
    @Column(name = "code_hash", columnDefinition = "text")
    private String codeHash;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    protected McpOAuthGrant() {
    }

    public McpOAuthGrant(String requestHash, String clientId, String redirectUri, String state, String codeChallenge,
            String requestedScope, Instant now, Instant expiresAt) {
        this.id = UUID.randomUUID();
        this.requestHash = requestHash;
        this.clientId = clientId;
        this.redirectUri = redirectUri;
        this.state = state;
        this.codeChallenge = codeChallenge;
        this.requestedScope = requestedScope;
        this.status = Status.PENDING;
        this.createdAt = now;
        this.expiresAt = expiresAt;
    }

    public UUID getId() { return id; }
    public String getClientId() { return clientId; }
    public String getRedirectUri() { return redirectUri; }
    public String getState() { return state; }
    public String getCodeChallenge() { return codeChallenge; }
    public String getRequestedScope() { return requestedScope; }
    public Status getStatus() { return status; }
    public UUID getUserId() { return userId; }
    public String getGrantedScope() { return grantedScope; }
    public Instant getExpiresAt() { return expiresAt; }

    public boolean isPending(Instant now) {
        return status == Status.PENDING && expiresAt.isAfter(now);
    }

    public void approve(UUID userId, String grantedScope, String codeHash, Instant codeExpiresAt) {
        this.status = Status.APPROVED;
        this.userId = userId;
        this.grantedScope = grantedScope;
        this.codeHash = codeHash;
        this.expiresAt = codeExpiresAt;
    }

    public void deny(UUID userId) {
        this.status = Status.DENIED;
        this.userId = userId;
    }

    public void exchanged() {
        this.status = Status.EXCHANGED;
    }
}
