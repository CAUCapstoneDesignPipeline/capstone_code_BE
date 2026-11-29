package com.example.capstone.mcp.oauth;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 토큰 대상(aud)으로 MCP 토큰과 앱 토큰을 나눈다(설계안 2.5 2단계).
 * - aud가 있는 토큰(원격 MCP 클라이언트용)은 /api/mcp에서만, 그리고 aud가 이 서버의 MCP 주소일 때만 받는다.
 * - 원격 OAuth가 켜져 있으면 /api/mcp는 aud가 없는 앱 토큰을 받지 않는다.
 * 어긋나면 기존 401 응답으로 끝낸다. 서명·만료 검증은 기존 JwtDecoder가 먼저 한다.
 */
public class McpTokenAudienceFilter extends OncePerRequestFilter {

    private final McpOAuthSettings settings;
    private final AuthenticationEntryPoint entryPoint;

    public McpTokenAudienceFilter(McpOAuthSettings settings, AuthenticationEntryPoint entryPoint) {
        this.settings = settings;
        this.entryPoint = entryPoint;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwt) {
            List<String> audience = jwt.getToken().getAudience();
            boolean mcpToken = audience != null && !audience.isEmpty();
            String path = request.getRequestURI().substring(request.getContextPath().length());
            boolean mcpPath = McpOAuthSettings.MCP_PATH.equals(path);
            boolean rejected = mcpToken
                    ? !mcpPath || !settings.enabled() || !audience.contains(settings.resource())
                    : mcpPath && settings.enabled();
            if (rejected) {
                SecurityContextHolder.clearContext();
                entryPoint.commence(request, response, new InsufficientAuthenticationException("token audience"));
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
