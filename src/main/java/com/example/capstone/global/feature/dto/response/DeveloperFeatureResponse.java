package com.example.capstone.global.feature.dto.response;

import java.time.Instant;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "기능 플래그 하나")
public record DeveloperFeatureResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "graph_v2") String key,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(description = "켜졌을 때 적용되는 범위. 범위를 정하는 플래그(지금은 analogy·reminder·connections_home·folder_link·login_tutorial·in_note_find·convert_handwriting·link_cards)에만 오고 다른 플래그에는 필드가 없다",
                allowableValues = {"all", "developers"})
        @JsonInclude(JsonInclude.Include.NON_NULL) String audience,
        @Schema(description = "마지막으로 바꾼 계정. 아직 아무도 바꾸지 않았거나 그 계정이 지워졌으면 null",
                requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) UpdatedBy updatedBy,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant updatedAt) {

    public record UpdatedBy(
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) String email) {
    }
}
