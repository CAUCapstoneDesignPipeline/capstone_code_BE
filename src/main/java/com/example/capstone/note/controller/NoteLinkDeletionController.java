package com.example.capstone.note.controller;

import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.example.capstone.note.service.NoteLinkDeletionService;

@RestController
@Tag(name = "연결")
@SecurityRequirement(name = "bearerAuth")
public class NoteLinkDeletionController {
    private final NoteLinkDeletionService service;
    public NoteLinkDeletionController(NoteLinkDeletionService service) { this.service = service; }

    @Operation(summary = "연결 끊기",
            description = "연결을 지웁니다. notes=keep이면 그 연결에서 온 노트를 읽기 전용인 채 남기고 응답에서 linkId만 빠집니다. "
                    + "notes=delete이면 그 노트를 노트 하나를 지울 때와 같은 규칙으로 모두 지웁니다. 되돌릴 수 없습니다. 기능 플래그와 무관합니다. "
                    + "notes가 없거나 keep·delete가 아니면 400, 없는 연결이나 다른 사용자의 연결은 404이고 아무것도 지우지 않습니다.")
    @DeleteMapping("/api/note-links/{linkId}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "현재 사용자 소유의 연결 UUID") @PathVariable UUID linkId,
            @Parameter(description = "keep 또는 delete") @RequestParam(required = false) String notes) {
        service.delete(UUID.fromString(jwt.getSubject()), linkId, notes);
        return ResponseEntity.noContent().build();
    }
}
