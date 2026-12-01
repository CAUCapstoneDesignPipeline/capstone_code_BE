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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.auth.service.DeveloperAccessService;
import com.example.capstone.global.feature.dto.response.DeveloperFeatureListResponse;
import com.example.capstone.global.feature.dto.response.DeveloperFeatureResponse;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.global.validation.TextValidation;

@RestController
@Tag(name = "개발자")
@SecurityRequirement(name = "bearerAuth")
public class DeveloperFeatureController {
    private final DeveloperAccessService access;
    private final FeatureFlagService features;
    private final ObjectMapper mapper;

    public DeveloperFeatureController(DeveloperAccessService access, FeatureFlagService features, ObjectMapper mapper) {
        this.access = access;
        this.features = features;
        this.mapper = mapper;
    }

    @Operation(summary = "기능 플래그 목록 (개발자)", description = "저장된 기능 플래그를 key 순으로 줍니다.")
    @GetMapping("/api/developer/features")
    public ResponseEntity<DeveloperFeatureListResponse> list(@AuthenticationPrincipal Jwt jwt) {
        access.require(UUID.fromString(jwt.getSubject()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new DeveloperFeatureListResponse(features.list()));
    }

    @Operation(summary = "기능 플래그 켜기·끄기 (개발자)",
            description = "모든 사용자에게 한꺼번에 적용되고 다음 요청부터 반영됩니다. 바꾼 계정과 시각을 기록합니다. "
                    + "개발자 계정이 아니면 403, enabled가 없거나 boolean이 아니면 400, 없는 key는 404입니다.")
    @PutMapping("/api/developer/features/{key}")
    public ResponseEntity<DeveloperFeatureResponse> change(@AuthenticationPrincipal Jwt jwt, @PathVariable String key,
            @RequestBody(required = false) String body) {
        UUID developer = UUID.fromString(jwt.getSubject());
        // 개발자 확인이 입력 검증보다 먼저다. 본문은 그 뒤에 직접 읽는다.
        access.require(developer);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(features.change(developer, key, enabled(body)));
    }

    private boolean enabled(String body) {
        JsonNode value;
        try {
            value = body == null || body.isBlank() ? null : mapper.readTree(body);
        } catch (RuntimeException exception) {
            value = null;
        }
        if (value == null || !value.isObject() || !value.path("enabled").isBoolean() || value.size() != 1) {
            throw TextValidation.invalid("enabled", "invalid", "enabled 값을 true 또는 false로 보내세요.");
        }
        return value.path("enabled").asBoolean();
    }
}
