package com.example.capstone.mcp;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 원격 MCP 연결 OAuth(BE #163): 메타데이터, DCR, 인가·동의, 토큰 교환·교체, 토큰 대상 분리, 쓰기 범위. */
@SpringBootTest(properties = {"capstone.mcp.enabled=true", "capstone.mcp.write-enabled=true",
        "capstone.mcp.oauth.enabled=true", "capstone.mcp.oauth.public-url=http://localhost"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class McpOAuthIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    static final String CLAUDE = "https://claude.ai/api/mcp/auth_callback";
    static final String RESOURCE = "http://localhost/api/mcp";
    static final String VERIFIER = "verifier-" + "x".repeat(50);

    // ---- 도우미 ----

    private String register(String... redirectUris) throws Exception {
        String body = mapper.writeValueAsString(Map.of("client_name", "Claude", "redirect_uris", List.of(redirectUris),
                "token_endpoint_auth_method", "none", "grant_types", List.of("authorization_code", "refresh_token")));
        JsonNode client = json(mvc.perform(MockMvcRequestBuilders.post("/api/oauth/register")
                .contentType("application/json").content(body)).andExpect(status().isCreated()));
        return client.path("client_id").asString();
    }

    private static String challenge(String verifier) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    private ResultActions authorize(Map<String, String> params) throws Exception {
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.get("/api/oauth/authorize");
        params.forEach(request::queryParam);
        return mvc.perform(request);
    }

    private Map<String, String> authorizeParams(String clientId, String redirect) throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", clientId);
        params.put("redirect_uri", redirect);
        params.put("code_challenge", challenge(VERIFIER));
        params.put("code_challenge_method", "S256");
        params.put("state", "state-123");
        params.put("scope", "capstone:read capstone:write");
        params.put("resource", RESOURCE);
        return params;
    }

    /** 인가 요청을 보내 동의 화면으로 가는 주소에서 request id를 꺼낸다. */
    private String consentRequest(String clientId, String redirect) throws Exception {
        String location = authorize(authorizeParams(clientId, redirect)).andExpect(status().isFound())
                .andReturn().getResponse().getHeader("Location");
        assertThat(location).startsWith("http://localhost:5173/oauth/consent?request=");
        return location.substring(location.indexOf("request=") + "request=".length());
    }

    private String decide(String request, String token, boolean approve, boolean allowWrite) throws Exception {
        return json(call("POST", "/api/oauth/requests/" + request + "/decision",
                mapper.writeValueAsString(Map.of("approve", approve, "allowWrite", allowWrite)), token)
                .andExpect(status().isOk())).path("redirectUrl").asString();
    }

    private static Map<String, String> query(String url) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            values.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return values;
    }

    private ResultActions token(Map<String, String> form) throws Exception {
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.post("/api/oauth/token")
                .contentType("application/x-www-form-urlencoded");
        form.forEach(request::param);
        return mvc.perform(request);
    }

    private JsonNode exchange(String clientId, String code, String redirect) throws Exception {
        return json(token(Map.of("grant_type", "authorization_code", "code", code, "client_id", clientId,
                "redirect_uri", redirect, "code_verifier", VERIFIER, "resource", RESOURCE)).andExpect(status().isOk()));
    }

    private JsonNode connect(String token, boolean allowWrite) throws Exception {
        String clientId = register(CLAUDE);
        String code = query(decide(consentRequest(clientId, CLAUDE), token, true, allowWrite)).get("code");
        JsonNode tokens = exchange(clientId, code, CLAUDE);
        ((tools.jackson.databind.node.ObjectNode) tokens).put("client_id", clientId);
        return tokens;
    }

    private static List<String> toolNames(JsonNode tools) {
        List<String> names = new java.util.ArrayList<>();
        tools.forEach(tool -> names.add(tool.path("name").asString()));
        return names;
    }

    // ---- 시험 ----

    @Test
    void publishesMetadataAndPointsUnauthenticatedCallsToIt() throws Exception {
        mvc.perform(MockMvcRequestBuilders.get("/.well-known/oauth-protected-resource/api/mcp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resource").value(RESOURCE))
                .andExpect(jsonPath("$.authorization_servers[0]").value("http://localhost"))
                .andExpect(jsonPath("$.scopes_supported[1]").value("capstone:write"))
                .andExpect(jsonPath("$.tls_client_certificate_bound_access_tokens").value(false))
                .andExpect(jsonPath("$.bearer_methods_supported[0]").value("header"));
        mvc.perform(MockMvcRequestBuilders.get("/.well-known/oauth-authorization-server"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.issuer").value("http://localhost"))
                .andExpect(jsonPath("$.authorization_endpoint").value("http://localhost/api/oauth/authorize"))
                .andExpect(jsonPath("$.token_endpoint").value("http://localhost/api/oauth/token"))
                .andExpect(jsonPath("$.registration_endpoint").value("http://localhost/api/oauth/register"))
                .andExpect(jsonPath("$.code_challenge_methods_supported[0]").value("S256"))
                .andExpect(jsonPath("$.token_endpoint_auth_methods_supported[0]").value("none"));
        mcpRaw(null, Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate",
                        "Bearer resource_metadata=\"http://localhost/.well-known/oauth-protected-resource/api/mcp\""));
        // 다른 경로의 401은 그대로다.
        mvc.perform(MockMvcRequestBuilders.get("/api/topics"))
                .andExpect(status().isUnauthorized()).andExpect(header().string("WWW-Authenticate", "Bearer"));
    }

    @Test
    void fullFlowConnectsCallsToolsAndRotatesRefreshTokens(CapturedOutput output) throws Exception {
        topic("운영체제");
        call("POST", "/api/topics", "{\"name\":\"타인 주제\"}", otherBearer);
        String clientId = register(CLAUDE);
        String request = consentRequest(clientId, CLAUDE);

        JsonNode consent = json(call("GET", "/api/oauth/requests/" + request, null).andExpect(status().isOk()));
        assertThat(consent.path("clientName").asString()).isEqualTo("Claude");
        assertThat(consent.path("redirectHost").asString()).isEqualTo("claude.ai");
        assertThat(consent.path("localClient").asBoolean()).isFalse();
        assertThat(consent.path("scopes").toString()).isEqualTo("[\"capstone:read\",\"capstone:write\"]");

        String redirect = decide(request, bearer, true, true);
        assertThat(redirect).startsWith(CLAUDE + "?code=");
        Map<String, String> back = query(redirect);
        assertThat(back.get("state")).isEqualTo("state-123");

        JsonNode tokens = exchange(clientId, back.get("code"), CLAUDE);
        assertThat(tokens.path("token_type").asString()).isEqualTo("Bearer");
        assertThat(tokens.path("expires_in").asInt()).isEqualTo(1800);
        assertThat(tokens.path("scope").asString()).isEqualTo("capstone:read capstone:write");
        String access = tokens.path("access_token").asString();
        String refresh = tokens.path("refresh_token").asString();

        assertThat(toolNames(rpc(access, "tools/list", Map.of()).path("result").path("tools")))
                .contains("list_topics", "create_note", "move_notes");
        JsonNode topics = callTool(access, "list_topics", Map.of()).path("structuredContent");
        assertThat(topics.path("topics")).hasSize(1);
        assertThat(topics.toString()).contains("운영체제").doesNotContain("타인 주제");

        // MCP 토큰은 /api/mcp 밖에서, 앱 토큰은 /api/mcp에서 받지 않는다.
        call("GET", "/api/notes", null, access).andExpect(status().isUnauthorized());
        mcpRaw(bearer, Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.containsString("resource_metadata")));

        JsonNode rotated = json(token(Map.of("grant_type", "refresh_token", "refresh_token", refresh,
                "client_id", clientId, "resource", RESOURCE)).andExpect(status().isOk()));
        String nextRefresh = rotated.path("refresh_token").asString();
        assertThat(nextRefresh).isNotEqualTo(refresh);
        assertThat(rotated.path("scope").asString()).isEqualTo("capstone:read capstone:write");
        callTool(rotated.path("access_token").asString(), "list_topics", Map.of());

        // 교체된 토큰을 다시 쓰면 같은 계열이 모두 폐기된다.
        token(Map.of("grant_type", "refresh_token", "refresh_token", refresh, "client_id", clientId))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_grant"));
        token(Map.of("grant_type", "refresh_token", "refresh_token", nextRefresh, "client_id", clientId))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_grant"));

        assertThat(output.getAll()).doesNotContain(access).doesNotContain(refresh).doesNotContain(back.get("code"))
                .doesNotContain(request);
    }

    @Test
    void codeNeedsPkceAndMatchingClientAndCanBeUsedOnce() throws Exception {
        String clientId = register(CLAUDE);
        String code = query(decide(consentRequest(clientId, CLAUDE), bearer, true, true)).get("code");

        token(Map.of("grant_type", "authorization_code", "code", code, "client_id", clientId, "redirect_uri", CLAUDE,
                "code_verifier", "wrong-" + "y".repeat(50)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_grant"));
        token(Map.of("grant_type", "authorization_code", "code", code, "client_id", register(CLAUDE),
                "redirect_uri", CLAUDE, "code_verifier", VERIFIER))
                .andExpect(jsonPath("$.error").value("invalid_grant"));
        token(Map.of("grant_type", "authorization_code", "code", code, "client_id", clientId,
                "redirect_uri", "http://localhost:9/other", "code_verifier", VERIFIER))
                .andExpect(jsonPath("$.error").value("invalid_grant"));
        token(Map.of("grant_type", "authorization_code", "code", code, "client_id", clientId, "redirect_uri", CLAUDE,
                "code_verifier", VERIFIER, "resource", "https://other.example/api/mcp"))
                .andExpect(jsonPath("$.error").value("invalid_target"));

        JsonNode tokens = exchange(clientId, code, CLAUDE);
        token(Map.of("grant_type", "authorization_code", "code", code, "client_id", clientId, "redirect_uri", CLAUDE,
                "code_verifier", VERIFIER)).andExpect(jsonPath("$.error").value("invalid_grant"));
        // 코드를 다시 쓰면 그 코드로 받은 refresh 토큰도 폐기된다.
        token(Map.of("grant_type", "refresh_token", "refresh_token", tokens.path("refresh_token").asString(),
                "client_id", clientId)).andExpect(jsonPath("$.error").value("invalid_grant"));
        token(Map.of("grant_type", "password", "username", "x")).andExpect(jsonPath("$.error").value("unsupported_grant_type"));
    }

    @Test
    void readOnlyConnectionHidesAndRejectsWriteTools() throws Exception {
        UUID id = note("읽기 전용 노트", null, "본문");
        JsonNode tokens = connect(bearer, false);
        assertThat(tokens.path("scope").asString()).isEqualTo("capstone:read");
        String access = tokens.path("access_token").asString();

        List<String> names = toolNames(rpc(access, "tools/list", Map.of()).path("result").path("tools"));
        assertThat(names).contains("list_topics", "search_notes", "get_note", "get_recommendations")
                .doesNotContain("create_note", "update_note", "rename_note", "create_topic", "move_notes",
                        "request_recommendations", "save_lecture_notes");
        JsonNode denied = callTool(access, "create_note", Map.of("title", "몰래"));
        assertThat(denied.path("isError").asBoolean()).isTrue();
        assertThat(denied.path("structuredContent").path("error").path("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(denied.path("structuredContent").path("error").path("details").path("requiredScope").asString())
                .isEqualTo("capstone:write");
        assertThat(json(call("GET", "/api/notes", null)).path("notes")).hasSize(1);
        assertThat(callTool(access, "get_note", Map.of("noteId", id.toString())).path("isError").asBoolean()).isFalse();
    }

    @Test
    void denyAndReuseOfConsentRequests() throws Exception {
        String clientId = register(CLAUDE);
        String request = consentRequest(clientId, CLAUDE);
        Map<String, String> back = query(decide(request, bearer, false, false));
        assertThat(back).containsEntry("error", "access_denied").containsEntry("state", "state-123");
        assertThat(back).doesNotContainKey("code");
        call("GET", "/api/oauth/requests/" + request, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        call("POST", "/api/oauth/requests/" + request + "/decision", "{\"approve\":true,\"allowWrite\":true}")
                .andExpect(status().isNotFound());
        call("GET", "/api/oauth/requests/not-a-request", null).andExpect(status().isNotFound());
        // 동의 API는 로그인한 앱 토큰이 필요하다.
        mvc.perform(MockMvcRequestBuilders.get("/api/oauth/requests/" + consentRequest(clientId, CLAUDE)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void registrationAndAuthorizeValidateClientsAndRedirects() throws Exception {
        mvc.perform(MockMvcRequestBuilders.post("/api/oauth/register").contentType("application/json")
                        .content("{\"redirect_uris\":[\"https://evil.example/callback\"]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_redirect_uri"));
        mvc.perform(MockMvcRequestBuilders.post("/api/oauth/register").contentType("application/json")
                        .content("{\"redirect_uris\":[\"" + CLAUDE + "\"],\"token_endpoint_auth_method\":\"client_secret_basic\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_client_metadata"));
        mvc.perform(MockMvcRequestBuilders.post("/api/oauth/register").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_redirect_uri"));

        // Claude Code는 루프백 주소를 쓰고 포트가 매번 달라질 수 있다.
        String local = register("http://localhost:3118/callback");
        String request = consentRequest(local, "http://localhost:50123/callback");
        JsonNode consent = json(call("GET", "/api/oauth/requests/" + request, null));
        assertThat(consent.path("localClient").asBoolean()).isTrue();
        authorize(authorizeParams(local, "http://localhost:50123/other")).andExpect(status().isBadRequest())
                .andExpect(header().doesNotExist("Location"));

        authorize(authorizeParams("mcp_unknown", CLAUDE)).andExpect(status().isBadRequest())
                .andExpect(header().doesNotExist("Location"));
        String clientId = register(CLAUDE);
        authorize(authorizeParams(clientId, "https://claude.ai/other")).andExpect(status().isBadRequest())
                .andExpect(header().doesNotExist("Location"));

        Map<String, Map<String, String>> redirected = Map.of(
                "invalid_target", Map.of("resource", "https://other.example/api/mcp"),
                "invalid_request", Map.of("code_challenge_method", "plain"),
                "invalid_scope", Map.of("scope", "capstone:admin"),
                "unsupported_response_type", Map.of("response_type", "token"));
        for (var entry : redirected.entrySet()) {
            Map<String, String> params = authorizeParams(clientId, CLAUDE);
            params.putAll(entry.getValue());
            String location = authorize(params).andExpect(status().isFound()).andReturn().getResponse().getHeader("Location");
            assertThat(query(location)).as(entry.getKey()).containsEntry("error", entry.getKey())
                    .containsEntry("state", "state-123");
        }
        Map<String, String> noChallenge = authorizeParams(clientId, CLAUDE);
        noChallenge.remove("code_challenge");
        assertThat(query(authorize(noChallenge).andReturn().getResponse().getHeader("Location")))
                .containsEntry("error", "invalid_request");
    }

    @Test
    void eachConnectionSeesOnlyItsOwnUserAndForeignAudiencesAreRejected() throws Exception {
        topic("A의 주제");
        call("POST", "/api/topics", "{\"name\":\"B의 주제\"}", otherBearer);
        String otherAccess = connect(otherBearer, true).path("access_token").asString();
        JsonNode topics = callTool(otherAccess, "list_topics", Map.of()).path("structuredContent");
        assertThat(topics.toString()).contains("B의 주제").doesNotContain("A의 주제");

        String foreign = tokens.issueMcp(userId, "https://other.example/api/mcp", "capstone:read capstone:write", "x");
        mcpRaw(foreign, Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list")).andExpect(status().isUnauthorized());
        call("GET", "/api/topics", null, foreign).andExpect(status().isUnauthorized());
    }
}
