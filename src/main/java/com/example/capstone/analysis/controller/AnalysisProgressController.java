package com.example.capstone.analysis.controller;

import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import com.example.capstone.analysis.dto.response.AnalysisProgressResponse;
import com.example.capstone.analysis.service.AnalysisProgressService;

@RestController
@Tag(name = "분석")
@SecurityRequirement(name = "bearerAuth")
public class AnalysisProgressController {
    private final AnalysisProgressService service;
    public AnalysisProgressController(AnalysisProgressService service) { this.service = service; }

    @Operation(summary = "분석 진행 현황 (노트 단위)",
            description = "내 노트가 얼마나 분석됐는지를 노트 수로 줍니다. 노트 하나는 analyzed, running, waiting, failed, excluded 가운데 많아야 한 곳에 셉니다. "
                    + "작업을 만들거나 바꾸지 않고 AI가 꺼져 있어도 저장된 값으로 답합니다. connections_home과 folder_link가 이 계정에 모두 꺼져 있으면 404입니다. Cache-Control: no-store.")
    @GetMapping("/api/analysis/progress")
    public ResponseEntity<AnalysisProgressResponse> get(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(UUID.fromString(jwt.getSubject())));
    }
}
