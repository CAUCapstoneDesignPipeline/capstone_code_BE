package com.example.capstone.auth.config;

import java.io.IOException;
import java.util.UUID;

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

import com.example.capstone.user.repository.AppUserRepository;

/**
 * 탈퇴한 계정의 토큰을 받지 않는다(rules.md "삭제와 탈퇴"). 서명·만료가 맞는 토큰이라도 subject의 사용자가 없으면 기존 401로 끝낸다.
 * 앱 토큰과 MCP 토큰(/api/mcp) 모두 같은 JwtDecoder를 거쳐 여기에 온다. 토큰을 발급할 때만 사용자를 보던 것을 요청마다 보게 한다.
 * 비용은 인증된 요청마다 app_user 기본 키 조회 한 번이다. 여러 서버에서 탈퇴를 바로 반영해야 해서 캐시하지 않는다.
 * 있는 사용자의 요청은 지나가므로 응답이 달라지지 않는다.
 */
public class AccountPresenceFilter extends OncePerRequestFilter {

    private final AppUserRepository users;
    private final AuthenticationEntryPoint entryPoint;

    public AccountPresenceFilter(AppUserRepository users, AuthenticationEntryPoint entryPoint) {
        this.users = users;
        this.entryPoint = entryPoint;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwt && !users.existsById(UUID.fromString(jwt.getToken().getSubject()))) {
            SecurityContextHolder.clearContext();
            entryPoint.commence(request, response, new InsufficientAuthenticationException("account deleted"));
            return;
        }
        chain.doFilter(request, response);
    }
}
