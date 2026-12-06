package com.example.capstone.note.controller;

import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.exception.ResponseAbortedException;
import com.example.capstone.note.service.NoteExportService;

@RestController
@Tag(name = "계정")
@SecurityRequirement(name = "bearerAuth")
public class NoteExportController {
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private final NoteExportService export;
    private final Clock clock;
    public NoteExportController(NoteExportService export, Clock clock) { this.export = export; this.clock = clock; }

    @Operation(summary = "노트 내보내기 (zip)",
            description = "이 계정의 노트를 주제 폴더 구조의 Markdown 파일로 묶어 줍니다. 기본은 직접 쓴 노트만이고 includeLinked=true면 연결한 폴더에서 온 노트도 넣습니다. "
                    + "파일은 주제/하위 주제/제목.md이고 미분류 노트는 맨 위에 둡니다. 쓸 수 없는 이름은 고치고 겹치면 번호를 붙입니다. "
                    + "노트가 없으면 빈 zip입니다. 기능 플래그와 무관하며 아무것도 저장하지 않습니다.")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "zip 파일", content = @Content(mediaType = "application/zip")),
        @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED: includeLinked가 true 또는 false가 아닙니다."),
        @ApiResponse(responseCode = "401", description = "UNAUTHENTICATED: 액세스 토큰이 없거나 만료되었습니다.")
    })
    @GetMapping("/api/account/export")
    public void download(@AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "true면 연결된 노트도 넣습니다. true·false가 아니면 400", example = "false")
            @RequestParam(required = false) String includeLinked, HttpServletResponse response) throws IOException {
        boolean linked = includeLinked(includeLinked);
        UUID userId = UUID.fromString(jwt.getSubject());
        // 경로는 헤더를 쓰기 전에 정한다. 여기서 난 오류는 보통 오류 응답이다.
        List<NoteExportService.Planned> plan = export.plan(userId, linked);
        response.setStatus(200);
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename("capstone-notes-" + DAY.format(LocalDate.now(clock.withZone(ZoneOffset.UTC))) + ".zip").build().toString());
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        try {
            export.writeZip(userId, plan, response.getOutputStream());
        } catch (IOException | RuntimeException failure) {
            // 쓰는 도중의 실패는 잘린 zip을 성공 응답으로 끝내지 않고 연결을 끊는다(GlobalExceptionHandler).
            throw new ResponseAbortedException(failure);
        }
    }

    private static boolean includeLinked(String value) {
        if (value == null || value.equals("false")) { return false; }
        if (value.equals("true")) { return true; }
        throw new ApiException(ErrorCode.VALIDATION_FAILED, "includeLinked는 true 또는 false여야 합니다.",
                Map.of("fields", List.of(Map.of("field", "includeLinked", "reason", "invalid"))));
    }
}
