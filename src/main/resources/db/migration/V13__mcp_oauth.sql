-- 원격 MCP 연결용 OAuth(설계안 2.5 2단계, BE #163). 기존 앱 로그인 테이블과 분리한다.
-- 원문 토큰·코드·동의 요청 id는 저장하지 않고 SHA-256만 저장한다.

-- 동적 등록(RFC 7591)으로 만든 공개 클라이언트. 비밀값은 없다.
CREATE TABLE mcp_oauth_client (
    id            uuid        PRIMARY KEY,
    client_id     text        NOT NULL UNIQUE,
    client_name   text        NOT NULL,
    redirect_uris text        NOT NULL,                -- JSON 배열
    created_at    timestamptz NOT NULL
);

-- 인가 요청 하나. 동의 대기(PENDING) → 허용(APPROVED, 코드 발급) 또는 거부(DENIED) → 코드 교환(EXCHANGED).
CREATE TABLE mcp_oauth_grant (
    id              uuid        PRIMARY KEY,
    request_hash    text        NOT NULL UNIQUE,
    client_id       text        NOT NULL REFERENCES mcp_oauth_client (client_id) ON DELETE CASCADE,
    redirect_uri    text        NOT NULL,
    state           text,
    code_challenge  text        NOT NULL,
    requested_scope text        NOT NULL,
    status          text        NOT NULL,
    user_id         uuid        REFERENCES app_user (id) ON DELETE CASCADE,
    granted_scope   text,
    code_hash       text        UNIQUE,
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz NOT NULL,
    CONSTRAINT mcp_oauth_grant_status CHECK (status IN ('PENDING', 'APPROVED', 'DENIED', 'EXCHANGED')),
    CONSTRAINT mcp_oauth_grant_expiry CHECK (expires_at > created_at)
);
CREATE INDEX mcp_oauth_grant_expiry ON mcp_oauth_grant (expires_at);

-- MCP 클라이언트의 refresh 토큰. 쓸 때마다 교체하고, 교체된 토큰을 다시 쓰면 같은 계열을 모두 폐기한다.
CREATE TABLE mcp_refresh_token (
    id             uuid        PRIMARY KEY,
    user_id        uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    client_id      text        NOT NULL REFERENCES mcp_oauth_client (client_id) ON DELETE CASCADE,
    grant_id       uuid        REFERENCES mcp_oauth_grant (id) ON DELETE SET NULL,
    family_id      uuid        NOT NULL,
    scope          text        NOT NULL,
    token_hash     text        NOT NULL UNIQUE,
    created_at     timestamptz NOT NULL,
    expires_at     timestamptz NOT NULL,
    revoked_at     timestamptz,
    replaced_by_id uuid        REFERENCES mcp_refresh_token (id) ON DELETE SET NULL,
    CONSTRAINT mcp_refresh_token_expiry CHECK (expires_at > created_at)
);
CREATE INDEX mcp_refresh_token_user_idx ON mcp_refresh_token (user_id);
CREATE INDEX mcp_refresh_token_family_idx ON mcp_refresh_token (family_id);
CREATE INDEX mcp_refresh_token_grant_idx ON mcp_refresh_token (grant_id);
