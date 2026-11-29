package com.example.capstone.mcp.oauth.controller;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

import com.example.capstone.mcp.oauth.McpOAuthSettings;
import com.example.capstone.mcp.oauth.service.McpOAuthService;

/**
 * 원격 MCP용 OAuth 엔드포인트(BE #163). capstone.mcp.enabled와 capstone.mcp.oauth.enabled가 모두 켜졌을 때만 생긴다.
 * 보호 리소스 메타데이터는 Spring Security가 SecurityConfig 설정대로 제공한다. 인가 서버 메타데이터·등록·인가·토큰은 Claude가 부르는 표준 경로이고, 동의 요청 조회·결정은 앱 화면이 앱 토큰으로 부른다.
 */
@RestController
@Tag(name = "MCP 연결")
@ConditionalOnExpression("${capstone.mcp.enabled:false} and ${capstone.mcp.oauth.enabled:false}")
public class McpOAuthController {

    private final McpOAuthService oauth;
    private final McpOAuthSettings settings;

    public McpOAuthController(McpOAuthService oauth, McpOAuthSettings settings) {
        this.oauth = oauth;
        this.settings = settings;
    }

    /** 인가 서버 메타데이터(RFC 8414). */
    @Hidden
    @GetMapping("/.well-known/oauth-authorization-server")
    public ResponseEntity<Map<String, Object>> authorizationServer() {
        String base = settings.issuer();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("issuer", base);
        body.put("authorization_endpoint", base + "/api/oauth/authorize");
        body.put("token_endpoint", base + "/api/oauth/token");
        body.put("registration_endpoint", base + "/api/oauth/register");
        body.put("scopes_supported", McpOAuthSettings.SCOPES);
        body.put("response_types_supported", List.of("code"));
        body.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
        body.put("token_endpoint_auth_methods_supported", List.of("none"));
        body.put("code_challenge_methods_supported", List.of("S256"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @Hidden
    @PostMapping(path = "/api/oauth/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, Object> metadata) {
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(oauth.register(metadata));
    }

    @Hidden
    @GetMapping("/api/oauth/authorize")
    public ResponseEntity<String> authorize(@RequestParam Map<String, String> params) {
        McpOAuthService.AuthorizeOutcome outcome = oauth.authorize(params);
        if (outcome.location() != null) {
            return ResponseEntity.status(302).location(URI.create(outcome.location()))
                    .cacheControl(CacheControl.noStore()).build();
        }
        String html = "<!doctype html><html lang=\"ko\"><meta charset=\"utf-8\"><title>CAPSTONE 연결</title>"
                + "<p>" + HtmlUtils.htmlEscape(outcome.errorPage()) + "</p></html>";
        return ResponseEntity.badRequest().contentType(new MediaType("text", "html", java.nio.charset.StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore()).body(html);
    }

    @Hidden
    @PostMapping(path = "/api/oauth/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Map<String, Object>> token(@RequestParam MultiValueMap<String, String> form) {
        Map<String, String> params = new LinkedHashMap<>();
        for (var entry : form.entrySet()) {
            if (entry.getValue().size() != 1) {
                return noStore(400, Map.of("error", "invalid_request"));
            }
            params.put(entry.getKey(), entry.getValue().get(0));
        }
        McpOAuthService.TokenResult result = oauth.token(params);
        return noStore(result.status(), result.body());
    }

    @Operation(summary = "MCP 연결 동의 요청 조회",
            description = "앱의 /oauth/consent 화면이 부릅니다. 어떤 클라이언트가 어떤 권한을 요청하는지 돌려줍니다. 만료·처리된 요청은 404입니다.")
    @SecurityRequirement(name = "bearerAuth")
    @GetMapping("/api/oauth/requests/{request}")
    public McpOAuthService.ConsentRequest consentRequest(@PathVariable String request) {
        return oauth.consentRequest(request);
    }

    @Operation(summary = "MCP 연결 허용·거부",
            description = "로그인한 사용자가 연결을 허용하거나 거부합니다. 응답의 redirectUrl로 브라우저를 이동시키세요. allowWrite가 false면 읽기 권한만 줍니다.")
    @SecurityRequirement(name = "bearerAuth")
    @PostMapping("/api/oauth/requests/{request}/decision")
    public Map<String, String> decide(@AuthenticationPrincipal Jwt jwt, @PathVariable String request,
            @RequestBody Decision decision) {
        boolean approve = Boolean.TRUE.equals(decision.approve());
        String redirect = oauth.decide(UUID.fromString(jwt.getSubject()), request, approve,
                Boolean.TRUE.equals(decision.allowWrite()));
        return Map.of("redirectUrl", redirect);
    }

    @ExceptionHandler(McpOAuthService.OAuthException.class)
    public ResponseEntity<Map<String, Object>> oauthError(McpOAuthService.OAuthException exception) {
        return noStore(400, Map.of("error", exception.error(), "error_description", exception.getMessage()));
    }

    private static ResponseEntity<Map<String, Object>> noStore(int status, Map<String, Object> body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache")
                .body(body);
    }

    public record Decision(Boolean approve, Boolean allowWrite) {
    }
}
