package com.example.capstone.mcp.oauth.service;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import com.example.capstone.auth.config.AuthEnvironment;
import com.example.capstone.auth.config.AuthProperties;
import com.example.capstone.auth.service.AccessTokenService;
import com.example.capstone.auth.service.RefreshTokenService;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.mcp.oauth.McpOAuthSettings;
import com.example.capstone.mcp.oauth.domain.McpOAuthClient;
import com.example.capstone.mcp.oauth.domain.McpOAuthGrant;
import com.example.capstone.mcp.oauth.domain.McpRefreshToken;
import com.example.capstone.mcp.oauth.repository.McpOAuthClientRepository;
import com.example.capstone.mcp.oauth.repository.McpOAuthGrantRepository;
import com.example.capstone.mcp.oauth.repository.McpRefreshTokenRepository;
import com.example.capstone.user.repository.AppUserRepository;
import com.example.capstone.user.repository.UserIdentityRepository;

/**
 * 원격 MCP 연결용 OAuth 2.1 인가 서버(설계안 2.5 2단계). 공개 클라이언트만 받는다:
 * 동적 등록(RFC 7591), 인가 코드 + PKCE S256, refresh 토큰 교체.
 * 로그인과 동의는 앱 화면(/oauth/consent)이 기존 로그인으로 처리하고, 이 서비스는 결과만 받는다.
 * 토큰·코드·요청 id는 해시로만 저장하고 로그에 남기지 않는다.
 */
@Service
public class McpOAuthService {

    static final Duration REQUEST_LIFETIME = Duration.ofMinutes(10);
    static final Duration CODE_LIFETIME = Duration.ofMinutes(5);
    static final Duration REFRESH_LIFETIME = Duration.ofDays(30);
    private static final Pattern VERIFIER = Pattern.compile("^[A-Za-z0-9\\-._~]{43,128}$");
    private static final Pattern CHALLENGE = Pattern.compile("^[A-Za-z0-9_-]{43}$");
    private static final int MAX_REDIRECT_URIS = 10;
    private static final int MAX_URI_LENGTH = 500;
    private static final int MAX_STATE_LENGTH = 500;
    private static final int MAX_CLIENT_NAME = 100;

    private final McpOAuthSettings settings;
    private final AuthProperties auth;
    private final McpOAuthClientRepository clients;
    private final McpOAuthGrantRepository grants;
    private final McpRefreshTokenRepository refreshTokens;
    private final AppUserRepository users;
    private final UserIdentityRepository identities;
    private final AccessTokenService accessTokens;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final boolean development;
    private final SecureRandom random = new SecureRandom();

    public McpOAuthService(McpOAuthSettings settings, AuthProperties auth, McpOAuthClientRepository clients,
            McpOAuthGrantRepository grants, McpRefreshTokenRepository refreshTokens, AppUserRepository users,
            UserIdentityRepository identities, AccessTokenService accessTokens, ObjectMapper mapper, Clock clock,
            Environment environment) {
        this.settings = settings;
        this.auth = auth;
        this.clients = clients;
        this.grants = grants;
        this.refreshTokens = refreshTokens;
        this.users = users;
        this.identities = identities;
        this.accessTokens = accessTokens;
        this.mapper = mapper;
        this.clock = clock;
        this.development = AuthEnvironment.isDevelopment(environment);
    }

    // ---- 동적 클라이언트 등록 (RFC 7591) ----

    @Transactional
    public Map<String, Object> register(Map<String, Object> metadata) {
        Object rawUris = metadata.get("redirect_uris");
        if (!(rawUris instanceof List<?> list) || list.isEmpty() || list.size() > MAX_REDIRECT_URIS) {
            throw new OAuthException("invalid_redirect_uri", "redirect_uris가 필요합니다.");
        }
        List<String> uris = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String uri) || uri.length() > MAX_URI_LENGTH || !registrable(uri)) {
                throw new OAuthException("invalid_redirect_uri", "허용되지 않은 redirect_uri입니다.");
            }
            if (!uris.contains(uri)) {
                uris.add(uri);
            }
        }
        Object method = metadata.get("token_endpoint_auth_method");
        if (method != null && !"none".equals(method)) {
            throw new OAuthException("invalid_client_metadata", "공개 클라이언트(token_endpoint_auth_method=none)만 등록할 수 있습니다.");
        }
        String name = clientName(metadata.get("client_name"));
        Instant now = clock.instant();
        McpOAuthClient client = clients.saveAndFlush(new McpOAuthClient("mcp_" + randomToken(), name,
                mapper.writeValueAsString(uris), now));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("client_id", client.getClientId());
        response.put("client_id_issued_at", now.getEpochSecond());
        response.put("client_name", name);
        response.put("redirect_uris", uris);
        response.put("grant_types", List.of("authorization_code", "refresh_token"));
        response.put("response_types", List.of("code"));
        response.put("token_endpoint_auth_method", "none");
        return response;
    }

    private static String clientName(Object raw) {
        if (!(raw instanceof String text)) {
            return "MCP 클라이언트";
        }
        String clean = Normalizer.normalize(text, Normalizer.Form.NFC).codePoints()
                .filter(cp -> !Character.isISOControl(cp))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString().trim();
        if (clean.isEmpty()) {
            return "MCP 클라이언트";
        }
        return clean.codePointCount(0, clean.length()) > MAX_CLIENT_NAME
                ? clean.substring(0, clean.offsetByCodePoints(0, MAX_CLIENT_NAME)) : clean;
    }

    private boolean registrable(String uri) {
        return settings.redirectUris().contains(uri) || (settings.allowLoopback() && loopback(uri) != null);
    }

    /** 루프백(Claude Code 등)은 포트를 빼고 비교한다. 다른 주소는 정확히 같아야 한다. */
    private boolean redirectMatches(List<String> registered, String requested) {
        if (registered.contains(requested)) {
            return true;
        }
        URI asked = loopback(requested);
        if (asked == null) {
            return false;
        }
        for (String uri : registered) {
            URI known = loopback(uri);
            if (known != null && known.getHost().equals(asked.getHost())
                    && java.util.Objects.equals(known.getRawPath(), asked.getRawPath())
                    && java.util.Objects.equals(known.getRawQuery(), asked.getRawQuery())) {
                return true;
            }
        }
        return false;
    }

    private static URI loopback(String uri) {
        try {
            URI parsed = new URI(uri);
            boolean host = "localhost".equals(parsed.getHost()) || "127.0.0.1".equals(parsed.getHost());
            return "http".equals(parsed.getScheme()) && host && parsed.getRawUserInfo() == null
                    && parsed.getRawFragment() == null ? parsed : null;
        } catch (java.net.URISyntaxException exception) {
            return null;
        }
    }

    // ---- 인가 요청 ----

    /**
     * 클라이언트나 redirect_uri가 틀리면 그 주소로 보내지 않고 오류 화면을 보인다(RFC 6749 4.1.2.1).
     * 나머지 오류는 redirect_uri로 error를 돌려준다. 정상이면 앱의 동의 화면으로 보낸다.
     */
    @Transactional
    public AuthorizeOutcome authorize(Map<String, String> params) {
        McpOAuthClient client = clients.findByClientId(nonNull(params.get("client_id"))).orElse(null);
        String redirectUri = params.get("redirect_uri");
        if (client == null || redirectUri == null || redirectUri.length() > MAX_URI_LENGTH
                || !redirectMatches(redirectUris(client), redirectUri)) {
            return AuthorizeOutcome.page("연결 요청이 올바르지 않습니다. Claude에서 연결을 처음부터 다시 시작하세요.");
        }
        String state = params.get("state");
        if (state != null && state.length() > MAX_STATE_LENGTH) {
            return AuthorizeOutcome.redirect(errorRedirect(redirectUri, "invalid_request", null));
        }
        if (!"code".equals(params.get("response_type"))) {
            return AuthorizeOutcome.redirect(errorRedirect(redirectUri, "unsupported_response_type", state));
        }
        String challenge = params.get("code_challenge");
        if (!"S256".equals(params.get("code_challenge_method")) || challenge == null || !CHALLENGE.matcher(challenge).matches()) {
            return AuthorizeOutcome.redirect(errorRedirect(redirectUri, "invalid_request", state));
        }
        String resource = params.get("resource");
        if (resource != null && !settings.resource().equals(resource)) {
            return AuthorizeOutcome.redirect(errorRedirect(redirectUri, "invalid_target", state));
        }
        String scope = requestedScope(params.get("scope"));
        if (scope == null) {
            return AuthorizeOutcome.redirect(errorRedirect(redirectUri, "invalid_scope", state));
        }
        String raw = randomToken();
        Instant now = clock.instant();
        grants.saveAndFlush(new McpOAuthGrant(RefreshTokenService.hash(raw), client.getClientId(), redirectUri, state,
                challenge, scope, now, now.plus(REQUEST_LIFETIME)));
        return AuthorizeOutcome.redirect(auth.appUrl() + "/oauth/consent?request=" + raw);
    }

    /** 빈 scope는 전부로 본다. 모르는 범위가 있으면 null. offline_access는 무시한다. */
    private static String requestedScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return String.join(" ", McpOAuthSettings.SCOPES);
        }
        Set<String> scopes = new LinkedHashSet<>();
        for (String scope : raw.trim().split("\\s+")) {
            if ("offline_access".equals(scope)) {
                continue;
            }
            if (!McpOAuthSettings.SCOPES.contains(scope)) {
                return null;
            }
            scopes.add(scope);
        }
        scopes.add(McpOAuthSettings.SCOPE_READ);
        return McpOAuthSettings.SCOPES.stream().filter(scopes::contains).reduce((a, b) -> a + " " + b).orElseThrow();
    }

    // ---- 동의 (앱 화면이 로그인한 사용자의 앱 토큰으로 부른다) ----

    @Transactional(readOnly = true)
    public ConsentRequest consentRequest(String raw) {
        McpOAuthGrant grant = pending(grants.findByRequestHash(hashOrEmpty(raw)).orElse(null));
        McpOAuthClient client = clients.findByClientId(grant.getClientId()).orElseThrow();
        URI redirect = URI.create(grant.getRedirectUri());
        boolean local = loopback(grant.getRedirectUri()) != null;
        return new ConsentRequest(client.getClientName(), redirect.getHost(), local,
                List.of(grant.getRequestedScope().split(" ")), grant.getExpiresAt());
    }

    @Transactional
    public String decide(UUID userId, String raw, boolean approve, boolean allowWrite) {
        McpOAuthGrant grant = pending(grants.lockByRequestHash(hashOrEmpty(raw)).orElse(null));
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다."));
        if (!approve) {
            grant.deny(userId);
            grants.flush();
            return errorRedirect(grant.getRedirectUri(), "access_denied", grant.getState());
        }
        boolean write = allowWrite && grant.getRequestedScope().contains(McpOAuthSettings.SCOPE_WRITE);
        String scope = write ? String.join(" ", McpOAuthSettings.SCOPES) : McpOAuthSettings.SCOPE_READ;
        String code = randomToken();
        grant.approve(userId, scope, RefreshTokenService.hash(code), clock.instant().plus(CODE_LIFETIME));
        grants.flush();
        Map<String, String> query = new LinkedHashMap<>();
        query.put("code", code);
        if (grant.getState() != null) {
            query.put("state", grant.getState());
        }
        return append(grant.getRedirectUri(), query);
    }

    private McpOAuthGrant pending(McpOAuthGrant grant) {
        if (grant == null || !grant.isPending(clock.instant())) {
            throw new ApiException(ErrorCode.NOT_FOUND, "연결 요청이 만료되었거나 이미 처리되었습니다. Claude에서 다시 연결하세요.");
        }
        return grant;
    }

    // ---- 토큰 ----

    /** 코드 재사용·토큰 재사용으로 폐기한 결과도 커밋해야 하므로 예외 대신 결과로 돌려준다. */
    @Transactional
    public TokenResult token(Map<String, String> params) {
        String grantType = params.get("grant_type");
        if ("authorization_code".equals(grantType)) {
            return exchangeCode(params);
        }
        if ("refresh_token".equals(grantType)) {
            return refresh(params);
        }
        return TokenResult.error(grantType == null ? "invalid_request" : "unsupported_grant_type");
    }

    private TokenResult exchangeCode(Map<String, String> params) {
        String code = params.get("code");
        String clientId = params.get("client_id");
        String verifier = params.get("code_verifier");
        if (code == null || clientId == null || verifier == null || params.get("redirect_uri") == null) {
            return TokenResult.error("invalid_request");
        }
        if (clients.findByClientId(clientId).isEmpty()) {
            return TokenResult.error("invalid_client");
        }
        McpOAuthGrant grant = grants.lockByCodeHash(RefreshTokenService.hash(code)).orElse(null);
        Instant now = clock.instant();
        if (grant == null || !grant.getClientId().equals(clientId)) {
            return TokenResult.error("invalid_grant");
        }
        if (grant.getStatus() == McpOAuthGrant.Status.EXCHANGED) {
            // 같은 코드를 두 번 쓰면 그 코드로 받은 토큰을 모두 폐기한다(RFC 6749 4.1.2).
            refreshTokens.revokeGrant(grant.getId(), now);
            return TokenResult.error("invalid_grant");
        }
        if (grant.getStatus() != McpOAuthGrant.Status.APPROVED || !grant.getExpiresAt().isAfter(now)
                || !grant.getRedirectUri().equals(params.get("redirect_uri"))
                || !pkce(verifier, grant.getCodeChallenge())) {
            return TokenResult.error("invalid_grant");
        }
        String resource = params.get("resource");
        if (resource != null && !settings.resource().equals(resource)) {
            return TokenResult.error("invalid_target");
        }
        if (!userUsable(grant.getUserId())) {
            return TokenResult.error("invalid_grant");
        }
        grant.exchanged();
        grants.flush();
        return issue(grant.getUserId(), clientId, grant.getId(), UUID.randomUUID(), grant.getGrantedScope(), now);
    }

    private TokenResult refresh(Map<String, String> params) {
        String raw = params.get("refresh_token");
        String clientId = params.get("client_id");
        if (raw == null || raw.length() > 128 || clientId == null) {
            return TokenResult.error("invalid_request");
        }
        McpRefreshToken token = refreshTokens.lockByTokenHash(RefreshTokenService.hash(raw)).orElse(null);
        Instant now = clock.instant();
        if (token == null || !token.getClientId().equals(clientId)) {
            return TokenResult.error("invalid_grant");
        }
        if (token.wasReplaced()) {
            refreshTokens.revokeFamily(token.getFamilyId(), now);
            return TokenResult.error("invalid_grant");
        }
        String resource = params.get("resource");
        if (resource != null && !settings.resource().equals(resource)) {
            return TokenResult.error("invalid_target");
        }
        if (!token.isUsable(now) || !userUsable(token.getUserId())) {
            return TokenResult.error("invalid_grant");
        }
        TokenResult next = issue(token.getUserId(), clientId, token.getGrantId(), token.getFamilyId(), token.getScope(), now);
        token.replaceWith(next.refreshTokenId(), now);
        refreshTokens.flush();
        return next;
    }

    private boolean userUsable(UUID userId) {
        if (userId == null || users.lockById(userId).isEmpty()) {
            return false;
        }
        return development || !identities.existsByUserIdAndProvider(userId, "dev");
    }

    private TokenResult issue(UUID userId, String clientId, UUID grantId, UUID familyId, String scope, Instant now) {
        String refresh = randomToken();
        McpRefreshToken saved = refreshTokens.saveAndFlush(new McpRefreshToken(userId, clientId, grantId, familyId, scope,
                RefreshTokenService.hash(refresh), now, now.plus(REFRESH_LIFETIME)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", accessTokens.issueMcp(userId, settings.resource(), scope, clientId));
        body.put("token_type", "Bearer");
        body.put("expires_in", AccessTokenService.LIFETIME.toSeconds());
        body.put("refresh_token", refresh);
        body.put("scope", scope);
        return new TokenResult(200, body, saved.getId());
    }

    static boolean pkce(String verifier, String challenge) {
        if (!VERIFIER.matcher(verifier).matches()) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            String computed = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
            return MessageDigest.isEqual(computed.getBytes(StandardCharsets.US_ASCII),
                    challenge.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    // ---- 공통 ----

    private List<String> redirectUris(McpOAuthClient client) {
        return mapper.readValue(client.getRedirectUris(), new TypeReference<List<String>>() { });
    }

    private static String errorRedirect(String redirectUri, String error, String state) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("error", error);
        if (state != null) {
            query.put("state", state);
        }
        return append(redirectUri, query);
    }

    private static String append(String uri, Map<String, String> query) {
        StringBuilder out = new StringBuilder(uri).append(uri.contains("?") ? '&' : '?');
        query.forEach((key, value) -> out.append(key).append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8)).append('&'));
        out.setLength(out.length() - 1);
        return out.toString();
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hashOrEmpty(String raw) {
        return raw == null || raw.length() > 128 ? "" : RefreshTokenService.hash(raw);
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    public record ConsentRequest(String clientName, String redirectHost, boolean localClient, List<String> scopes,
            Instant expiresAt) {
    }

    public record AuthorizeOutcome(String location, String errorPage) {
        static AuthorizeOutcome redirect(String location) { return new AuthorizeOutcome(location, null); }
        static AuthorizeOutcome page(String message) { return new AuthorizeOutcome(null, message); }
    }

    public record TokenResult(int status, Map<String, Object> body, UUID refreshTokenId) {
        static TokenResult error(String error) {
            return new TokenResult(400, Map.of("error", error), null);
        }
        public boolean successful() { return status == 200; }
        @Override public String toString() { return "TokenResult[status=" + status + "]"; }
    }

    /** RFC 7591·6749 오류: {error, error_description}, HTTP 400. */
    public static class OAuthException extends RuntimeException {
        private final String error;
        public OAuthException(String error, String description) {
            super(description);
            this.error = error;
        }
        public String error() { return error; }
    }

}
