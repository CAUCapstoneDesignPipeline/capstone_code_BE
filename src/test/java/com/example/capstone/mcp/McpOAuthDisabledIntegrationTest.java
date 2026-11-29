package com.example.capstone.mcp;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 원격 OAuth 기본값(꺼짐): OAuth 경로는 없고, /api/mcp는 1단계처럼 앱 토큰을 받으며 aud 있는 토큰은 어디서도 받지 않는다. */
@SpringBootTest(properties = {"capstone.mcp.enabled=true", "capstone.mcp.oauth.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class McpOAuthDisabledIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");

    @Test
    void oauthEndpointsAreAbsentAndLocalTokensStillWork() throws Exception {
        mvc.perform(MockMvcRequestBuilders.get("/.well-known/oauth-authorization-server")).andExpect(status().isNotFound());
        // 보호 리소스 메타데이터는 Spring Security 기본값 그대로이고 인가 서버를 알리지 않는다.
        mvc.perform(MockMvcRequestBuilders.get("/.well-known/oauth-protected-resource/api/mcp"))
                .andExpect(jsonPath("$.authorization_servers").doesNotExist());
        mvc.perform(MockMvcRequestBuilders.post("/api/oauth/register").contentType("application/json")
                .content("{\"redirect_uris\":[\"https://claude.ai/api/mcp/auth_callback\"]}")).andExpect(status().isNotFound());
        mvc.perform(MockMvcRequestBuilders.get("/api/oauth/authorize")).andExpect(status().isNotFound());
        mcpRaw(null, Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"))
                .andExpect(status().isUnauthorized()).andExpect(header().string("WWW-Authenticate", "Bearer"));
        rpc(bearer, "tools/list", Map.of());

        String mcpToken = tokens.issueMcp(userId, "http://localhost/api/mcp", "capstone:read", "x");
        mcpRaw(mcpToken, Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list")).andExpect(status().isUnauthorized());
        call("GET", "/api/topics", null, mcpToken).andExpect(status().isUnauthorized());
    }
}
