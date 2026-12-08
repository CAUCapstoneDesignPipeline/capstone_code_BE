package com.example.capstone.analysis.controller;

import java.io.IOException;
import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import com.example.capstone.analysis.dto.response.AnalysisBatchResponse;
import com.example.capstone.analysis.service.AnalysisBatchService;
import com.example.capstone.global.request.LimitedBody;

@RestController
@Tag(name = "분석")
@SecurityRequirement(name = "bearerAuth")
public class AnalysisBatchController {
    private final AnalysisBatchService service;
    public AnalysisBatchController(AnalysisBatchService service) { this.service = service; }

    // 본문은 플래그를 확인한 뒤 해석해야 하므로(꺼진 계정은 본문이 틀려도 404) 확인을 마친 뒤 한도까지만 바이트로 읽는다.
    @Operation(summary = "일괄 분석 접수",
            description = "여러 노트의 분석을 한 번에 접수합니다. noteIds를 보내지 않으면 지금 본문이 분석되지 않았고 대기·진행 중이 아닌 내 노트 전부입니다. "
                    + "빈 본문, 50,000자 초과, 이미 분석됨, 이미 대기·진행 중인 노트는 넘어가며 accepted가 0이어도 202입니다. "
                    + "계정의 기다리는 일괄 작업은 서버가 정한 수(기본 1,000개)까지이고 자리가 모자라면 최근에 고친 노트부터 접수하고 나머지는 넘어갑니다. "
                    + "일괄 작업은 노트 하나를 요청한 작업보다 뒤에 돌고 마감(15분)은 실행을 시작할 때부터 셉니다. 접수하고 24시간 안에 시작하지 못하면 시간 초과입니다. "
                    + "connections_home과 folder_link가 모두 꺼져 있으면 404, 없는 노트나 다른 사용자의 노트가 있으면 404이고 아무것도 접수하지 않습니다. AI가 꺼져 있으면 503입니다.")
    @PostMapping("/api/analysis/batch")
    public ResponseEntity<AnalysisBatchResponse> request(@AuthenticationPrincipal Jwt jwt, HttpServletRequest request) throws IOException {
        UUID user = UUID.fromString(jwt.getSubject());
        service.checkEnabled(user);
        LimitedBody body = LimitedBody.read(request, LimitedBody.SMALL_JSON_BYTES);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.request(user, body));
    }
}
