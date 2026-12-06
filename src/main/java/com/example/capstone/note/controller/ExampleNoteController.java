package com.example.capstone.note.controller;

import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import com.example.capstone.note.dto.response.ExampleNotesResponse;
import com.example.capstone.note.service.ExampleNoteService;

@RestController
@Tag(name = "노트")
@SecurityRequirement(name = "bearerAuth")
public class ExampleNoteController {
    private final ExampleNoteService service;
    public ExampleNoteController(ExampleNoteService service) { this.service = service; }

    @Operation(summary = "예시 노트 넣기",
            description = "팀이 쓴 예시 노트 묶음을 이 계정에 복사합니다. 과목마다 최상위 주제를 만들고 같은 이름의 최상위 주제가 있으면 그 주제에 넣습니다. "
                    + "같은 주제에 같은 제목의 노트가 있으면 넣지 않습니다. 이미 예시 노트가 있거나 모든 노트가 제목 충돌로 건너뛰어져 하나도 넣지 못했으면 "
                    + "200으로 지금 수를 줍니다. "
                    + "분석 작업은 만들지 않습니다. 기능 플래그 connections_home이 이 계정에 꺼져 있으면 404입니다.")
    @PostMapping("/api/example-notes")
    public ResponseEntity<ExampleNotesResponse> install(@AuthenticationPrincipal Jwt jwt) {
        var installed = service.install(UUID.fromString(jwt.getSubject()));
        return ResponseEntity.status(installed.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .cacheControl(CacheControl.noStore()).body(new ExampleNotesResponse(installed.noteCount()));
    }

    @Operation(summary = "예시 노트 모두 지우기",
            description = "이 계정의 예시 노트를 사용자가 고친 것까지 모두 지웁니다. 노트 하나를 지울 때와 같은 규칙으로 처리하고, "
                    + "넣기가 만든 주제는 노트와 하위 주제가 없을 때만 함께 지웁니다. 기능 플래그와 무관하며 예시 노트가 없어도 204입니다. "
                    + "분석 근거가 붙은 노트는 근거로 쓰인 노트의 삭제를 허용하는 변경이 들어오기 전까지 409 NOTE_DELETE_BLOCKED로 거절되고 이 요청은 아무것도 지우지 않습니다.")
    @DeleteMapping("/api/example-notes")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt) {
        service.deleteAll(UUID.fromString(jwt.getSubject()));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
