package com.example.capstone.health.controller;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.example.capstone.auth.config.AuthenticationErrorHandler;
import com.example.capstone.auth.config.JwtConfig;
import com.example.capstone.auth.config.SecurityConfig;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.example.capstone.mcp.oauth.McpOAuthSettings;

@WebMvcTest(HealthController.class)
@Import({SecurityConfig.class, JwtConfig.class, AuthenticationErrorHandler.class, McpOAuthSettings.class})
@ActiveProfiles("test")
class HealthControllerTest {
    /** 인증 단계의 사용자 확인(AccountPresenceFilter)이 쓴다. 이 시험은 DB 없이 돈다. */
    @MockitoBean
    private com.example.capstone.user.repository.AppUserRepository accounts;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void returnsUpAsJson() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(content().json("{\"status\":\"UP\"}"));
    }
}
