package com.example.capstone.auth.config;

import java.net.URI;
import java.io.IOException;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.filter.CorsFilter;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.response.ErrorResponse;
import com.example.capstone.mcp.oauth.McpOAuthSettings;
import com.example.capstone.mcp.oauth.McpTokenAudienceFilter;
import com.example.capstone.user.repository.AppUserRepository;
import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class SecurityConfig {

    private static final String[] MCP_OAUTH_PUBLIC_GET = {
            "/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/**",
            "/.well-known/oauth-authorization-server", "/api/oauth/authorize"};
    private static final String[] MCP_OAUTH_PUBLIC_POST = {"/api/oauth/register", "/api/oauth/token"};

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, AuthenticationErrorHandler errors,
            Environment environment, UrlBasedCorsConfigurationSource source, ObjectMapper mapper,
            McpOAuthSettings mcpOAuth, AppUserRepository users) throws Exception {
        CorsFilter corsFilter = new CorsFilter(source);
        corsFilter.setCorsProcessor(new DefaultCorsProcessor() {
            @Override
            protected void rejectRequest(ServerHttpResponse response) throws IOException {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                mapper.writeValue(response.getBody(), ErrorResponse.of(ErrorCode.FORBIDDEN,
                        "허용된 앱에서 요청해 주세요.", Map.of()));
            }
        });
        DefaultBearerTokenResolver bearer = new DefaultBearerTokenResolver();
        http.addFilterBefore(corsFilter, BearerTokenAuthenticationFilter.class)
                .addFilterAfter(new McpTokenAudienceFilter(mcpOAuth, errors), BearerTokenAuthenticationFilter.class)
                // 탈퇴한 계정의 토큰(앱·MCP)은 서명이 맞아도 401이다.
                .addFilterAfter(new AccountPresenceFilter(users, errors), McpTokenAudienceFilter.class)
                .cors(cors -> cors.disable())
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> {
                    requests.requestMatchers(HttpMethod.GET,
                            "/api/v1/health", "/actuator/health", "/actuator/health/**", "/api/capabilities").permitAll();
                    requests.requestMatchers(HttpMethod.GET, "/api/auth/providers",
                            "/api/auth/oauth2/{provider}", "/api/auth/oauth2/{provider}/callback").permitAll();
                    requests.requestMatchers(HttpMethod.POST,
                            "/api/auth/refresh", "/api/auth/logout", "/api/auth/dev/token").permitAll();
                    // 원격 MCP OAuth의 공개 경로. 원격 OAuth가 꺼져 있으면 처리기가 없어 404다.
                    requests.requestMatchers(HttpMethod.GET, MCP_OAUTH_PUBLIC_GET).permitAll();
                    requests.requestMatchers(HttpMethod.POST, MCP_OAUTH_PUBLIC_POST).permitAll();
                    if (environment.matchesProfiles("local", "test")) {
                        requests.requestMatchers(HttpMethod.GET,
                                "/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs", "/v3/api-docs/**",
                                "/v3/api-docs.yaml").permitAll();
                    }
                    requests.anyRequest().authenticated();
                })
                .exceptionHandling(exceptions -> exceptions.authenticationEntryPoint(errors))
                .oauth2ResourceServer(resource -> resource
                        .bearerTokenResolver(request -> {
                            String path = request.getRequestURI().substring(request.getContextPath().length());
                            boolean publicGet = "GET".equals(request.getMethod())
                                    && (path.equals("/api/capabilities") || path.equals("/api/auth/providers")
                                        || path.startsWith("/api/auth/oauth2/"));
                            boolean publicPost = "POST".equals(request.getMethod()) && List.of(
                                    "/api/auth/refresh", "/api/auth/logout", "/api/auth/dev/token").contains(path);
                            boolean mcpOAuthPublic = ("GET".equals(request.getMethod())
                                    && (path.startsWith("/.well-known/") || path.equals("/api/oauth/authorize")))
                                    || ("POST".equals(request.getMethod()) && List.of(MCP_OAUTH_PUBLIC_POST).contains(path));
                            return publicGet || publicPost || mcpOAuthPublic ? null : bearer.resolve(request);
                        })
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint(errors)
                        // Spring Security가 /.well-known/oauth-protected-resource/**를 항상 제공한다.
                        // 원격 MCP OAuth가 켜졌을 때만 MCP 주소·인가 서버·범위로 채우고, 꺼져 있으면 기본값을 그대로 둔다.
                        .protectedResourceMetadata(metadata -> metadata.protectedResourceMetadataCustomizer(builder -> {
                            if (mcpOAuth.enabled()) {
                                builder.resource(mcpOAuth.resource())
                                        .authorizationServers(servers -> { servers.clear(); servers.add(mcpOAuth.issuer()); })
                                        .scopes(scopes -> { scopes.clear(); scopes.addAll(McpOAuthSettings.SCOPES); })
                                        .tlsClientCertificateBoundAccessTokens(false)
                                        .resourceName("CAPSTONE 노트");
                            }
                        })));
        return http.build();
    }

    @Bean
    UrlBasedCorsConfigurationSource corsConfigurationSource(AuthProperties properties) {
        URI app;
        try {
            app = URI.create(properties.appUrl());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("CAPSTONE_APP_URL must be an HTTP(S) origin");
        }
        if (app.getHost() == null || !("http".equals(app.getScheme()) || "https".equals(app.getScheme()))
                || app.getRawUserInfo() != null || app.getRawQuery() != null || app.getRawFragment() != null
                || (app.getRawPath() != null && !app.getRawPath().isEmpty())) {
            throw new IllegalStateException("CAPSTONE_APP_URL must be an HTTP(S) origin without a path");
        }
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(List.of(properties.appUrl()));
        cors.setAllowCredentials(true);
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);
        return source;
    }
}
