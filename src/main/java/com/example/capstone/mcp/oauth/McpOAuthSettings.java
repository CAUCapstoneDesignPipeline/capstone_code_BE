package com.example.capstone.mcp.oauth;

import java.net.URI;
import java.util.List;
import java.util.Set;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.example.capstone.auth.config.AuthEnvironment;

/**
 * 원격 MCP OAuth 설정. 보안 필터와 오류 응답도 읽어야 하므로 MCP 스위치와 관계없이 항상 만든다.
 * capstone.mcp.enabled와 capstone.mcp.oauth.enabled가 모두 켜졌을 때만 동작한다.
 */
@Component
public class McpOAuthSettings {

    public static final String SCOPE_READ = "capstone:read";
    public static final String SCOPE_WRITE = "capstone:write";
    public static final List<String> SCOPES = List.of(SCOPE_READ, SCOPE_WRITE);
    public static final String MCP_PATH = "/api/mcp";

    private final boolean enabled;
    private final String publicUrl;
    private final Set<String> redirectUris;
    private final boolean allowLoopback;

    public McpOAuthSettings(Environment environment) {
        this.enabled = environment.getProperty("capstone.mcp.enabled", Boolean.class, false)
                && environment.getProperty("capstone.mcp.oauth.enabled", Boolean.class, false);
        String url = environment.getProperty("capstone.mcp.oauth.public-url", "").trim();
        this.publicUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.redirectUris = Set.copyOf(List.of(environment.getProperty("capstone.mcp.oauth.redirect-uris",
                String[].class, new String[] {"https://claude.ai/api/mcp/auth_callback"})));
        this.allowLoopback = environment.getProperty("capstone.mcp.oauth.allow-loopback", Boolean.class, true);
        if (enabled) {
            validate(this.publicUrl, AuthEnvironment.isDevelopment(environment));
        }
    }

    private static void validate(String url, boolean development) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("CAPSTONE_MCP_OAUTH_PUBLIC_URL must be an HTTPS origin");
        }
        boolean https = "https".equals(uri.getScheme());
        boolean localHttp = development && "http".equals(uri.getScheme());
        if (uri.getHost() == null || !(https || localHttp) || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
            throw new IllegalStateException("CAPSTONE_MCP_OAUTH_PUBLIC_URL must be an HTTPS origin without a path");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** 인가 서버 발급자. 메타데이터는 {issuer}/.well-known/oauth-authorization-server에 둔다. */
    public String issuer() {
        return publicUrl;
    }

    /** 보호 리소스(MCP 서버)의 정식 주소이자 MCP 토큰의 aud. */
    public String resource() {
        return publicUrl + MCP_PATH;
    }

    public String resourceMetadataUrl() {
        return publicUrl + "/.well-known/oauth-protected-resource" + MCP_PATH;
    }

    public Set<String> redirectUris() {
        return redirectUris;
    }

    public boolean allowLoopback() {
        return allowLoopback;
    }
}
