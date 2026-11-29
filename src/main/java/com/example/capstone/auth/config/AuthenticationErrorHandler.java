package com.example.capstone.auth.config;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.response.ErrorResponse;
import com.example.capstone.mcp.oauth.McpOAuthSettings;

@Component
public class AuthenticationErrorHandler implements AuthenticationEntryPoint {

    private final ObjectMapper objectMapper;
    private final McpOAuthSettings mcpOAuth;

    public AuthenticationErrorHandler(ObjectMapper objectMapper, McpOAuthSettings mcpOAuth) {
        this.objectMapper = objectMapper;
        this.mcpOAuth = mcpOAuth;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException exception) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        String path = request.getRequestURI().substring(request.getContextPath().length());
        // 원격 MCP 클라이언트는 이 401의 resource_metadata로 인가 서버를 찾는다(MCP 인가 사양, RFC 9728).
        response.setHeader("WWW-Authenticate", mcpOAuth.enabled() && McpOAuthSettings.MCP_PATH.equals(path)
                ? "Bearer resource_metadata=\"" + mcpOAuth.resourceMetadataUrl() + "\""
                : "Bearer");
        objectMapper.writeValue(response.getOutputStream(),
                ErrorResponse.of(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다.", Map.of()));
    }
}
