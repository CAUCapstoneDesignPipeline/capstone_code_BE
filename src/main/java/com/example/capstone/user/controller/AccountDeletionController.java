package com.example.capstone.user.controller;

import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import com.example.capstone.auth.service.AuthCookieService;
import com.example.capstone.user.dto.request.AccountDeletionRequest;
import com.example.capstone.user.service.AccountDeletionService;

@RestController
@Tag(name = "계정")
@SecurityRequirement(name = "bearerAuth")
public class AccountDeletionController {
    private final AccountDeletionService service;
    private final AuthCookieService cookies;

    public AccountDeletionController(AccountDeletionService service, AuthCookieService cookies) {
        this.service = service;
        this.cookies = cookies;
    }

    @Operation(summary = "탈퇴 (계정과 모든 자료 삭제)",
            description = "로그인한 사용자의 계정과 노트·주제·분석 결과·답·연결·가져오기 원본·로그인 신원·토큰을 모두 지웁니다. 되돌릴 수 없습니다. "
                    + "confirm은 사용자가 직접 입력한 \"계정 삭제\"여야 하며 다르거나 없으면 400이고 아무것도 지우지 않습니다. "
                    + "성공하면 204와 함께 refresh 쿠키를 만료시킵니다. 이미 발급된 액세스 토큰과 MCP 토큰은 그 뒤로 401입니다.")
    @PostMapping("/api/account/delete")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt,
            @RequestBody(required = false) AccountDeletionRequest request) {
        service.delete(UUID.fromString(jwt.getSubject()), request == null ? null : request.confirm());
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookies.clearRefresh()).build();
    }
}
