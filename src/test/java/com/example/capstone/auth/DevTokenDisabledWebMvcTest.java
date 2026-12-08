package com.example.capstone.auth;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import com.example.capstone.auth.config.AuthenticationErrorHandler;
import com.example.capstone.auth.config.JwtConfig;
import com.example.capstone.auth.config.SecurityConfig;
import com.example.capstone.auth.controller.AuthProviderController;
import com.example.capstone.auth.controller.DevTokenController;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.example.capstone.mcp.oauth.McpOAuthSettings;

@WebMvcTest({AuthProviderController.class, DevTokenController.class})
@Import({SecurityConfig.class, JwtConfig.class, AuthenticationErrorHandler.class, McpOAuthSettings.class})
@ActiveProfiles("test")
@TestPropertySource(properties = "capstone.auth.dev-token.enabled=false")
class DevTokenDisabledWebMvcTest {
    /** 인증 단계의 사용자 확인(AccountPresenceFilter)이 쓴다. 이 시험은 DB 없이 돈다. */
    @MockitoBean
    private com.example.capstone.user.repository.AppUserRepository accounts;
    @Autowired private MockMvc mvc;
    @Test
    void disabledLoginIs404AndNotAdvertised() throws Exception {
        mvc.perform(post("/api/auth/dev/token").header("Authorization", "Bearer invalid")
                .contentType("application/json").content("{}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(get("/api/auth/providers")).andExpect(jsonPath("$.devTokenEnabled").value(false));
    }
}
