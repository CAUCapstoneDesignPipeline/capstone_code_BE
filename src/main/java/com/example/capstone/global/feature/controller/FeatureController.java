package com.example.capstone.global.feature.controller;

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
import com.example.capstone.global.feature.dto.response.FeaturesResponse;
import com.example.capstone.global.feature.service.FeatureFlagService;

@RestController
@Tag(name = "기능")
@SecurityRequirement(name = "bearerAuth")
public class FeatureController {
    private final FeatureFlagService features;

    public FeatureController(FeatureFlagService features) {
        this.features = features;
    }

    @Operation(summary = "켜진 기능",
            description = "로그인한 사용자에게 보일 기능입니다. 값은 모든 사용자에게 같고 요청마다 저장된 값을 읽습니다. 공개 GET /capabilities와는 별개입니다. "
                    + "analogyEnabled·reminderEnabled·connectionsHomeEnabled·folderLinkEnabled·loginTutorialEnabled·inNoteFindEnabled·convertHandwritingEnabled·linkCardsEnabled만 계정에 따라 다르며 켜진 계정에만 옵니다. "
                    + "conversionEnabled는 파일 변환을 시작할 수 있는 서버에서만 옵니다.")
    @GetMapping("/api/features")
    public ResponseEntity<FeaturesResponse> features(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(features.features(UUID.fromString(jwt.getSubject())));
    }
}
