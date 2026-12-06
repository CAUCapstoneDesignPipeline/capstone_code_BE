package com.example.capstone.link.controller;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import com.example.capstone.link.config.NoteLinkProperties;
import com.example.capstone.link.dto.response.NoteLinkListResponse;
import com.example.capstone.link.dto.response.NoteLinkResponse;
import com.example.capstone.link.dto.response.NoteLinkSyncFileResultsResponse;
import com.example.capstone.link.dto.response.NoteLinkSyncResponse;
import com.example.capstone.link.service.NoteLinkService;
import com.example.capstone.link.service.NoteLinkSyncService;

/**
 * 폴더 연결(#216, docs #63). 본문은 플래그를 확인한 뒤에 읽어야 하므로(꺼진 계정은 본문이 틀려도 404) 바이트로 받아 서비스가 해석한다.
 */
@RestController
@Tag(name = "연결")
@SecurityRequirement(name = "bearerAuth")
public class NoteLinkController {
    private final NoteLinkService links;
    private final NoteLinkSyncService syncs;
    private final NoteLinkProperties properties;

    public NoteLinkController(NoteLinkService links, NoteLinkSyncService syncs, NoteLinkProperties properties) {
        this.links = links; this.syncs = syncs; this.properties = properties;
    }

    @Operation(summary = "연결 목록", description = "만든 순서로 줍니다. 기능 플래그와 무관하며 연결이 없으면 빈 목록입니다. Cache-Control: no-store.")
    @GetMapping("/api/note-links")
    public ResponseEntity<NoteLinkListResponse> list(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(links.list(user(jwt)));
    }

    @Operation(summary = "연결 만들기",
            description = "폴더 연결 하나를 만듭니다. 노트는 이어서 동기화로 넣습니다. 계정당 10개를 넘으면 409 NOTE_LINK_LIMIT_EXCEEDED입니다. "
                    + "기능 플래그 folder_link가 이 계정에 꺼져 있으면 본문이 틀려도 404입니다.")
    @PostMapping("/api/note-links")
    public ResponseEntity<NoteLinkResponse> create(@AuthenticationPrincipal Jwt jwt, @RequestBody(required = false) byte[] body) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(links.create(user(jwt), body));
    }

    @Operation(summary = "동기화 시작",
            description = "동기화 한 번을 시작하고 그 id와 한도를 줍니다. 진행 중인 동기화가 있으면 새것으로 바뀌고 앞의 id는 409 NOTE_LINK_SYNC_CONFLICT가 됩니다. "
                    + "folder_link가 꺼져 있거나 없는 연결·다른 사용자의 연결이면 404입니다.")
    @PostMapping("/api/note-links/{linkId}/syncs")
    public ResponseEntity<NoteLinkSyncResponse> start(@AuthenticationPrincipal Jwt jwt, @PathVariable String linkId) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(links.start(user(jwt), linkId));
    }

    @Operation(summary = "동기화 파일 보내기",
            description = "폴더 안 파일의 목록과 바뀐 파일의 본문을 보냅니다. 결과는 요청과 같은 순서·개수이며 status는 created, updated, unchanged, needs_body, skipped입니다. "
                    + "경로 형식이 틀리거나 같은 경로가 두 번 있으면 400, 파일 수·요청 크기·연결의 노트 수 한도를 넘으면 413 UPLOAD_LIMIT_EXCEEDED이고 그 요청은 반영하지 않습니다. "
                    + "분석 작업은 만들지 않습니다.")
    @PostMapping("/api/note-links/{linkId}/syncs/{syncId}/files")
    public ResponseEntity<NoteLinkSyncFileResultsResponse> files(@AuthenticationPrincipal Jwt jwt, @PathVariable String linkId,
            @PathVariable String syncId, HttpServletRequest request) throws IOException {
        int limit = properties.requestBytes();
        byte[] body;
        boolean tooLarge;
        if (request.getContentLengthLong() > limit) {
            body = new byte[0];
            tooLarge = true;
        } else {
            // 한도보다 1바이트 더 읽어 넘는지만 본다. 넘으면 나머지는 읽지 않는다.
            try (InputStream in = request.getInputStream()) {
                body = in.readNBytes(limit + 1);
            }
            tooLarge = body.length > limit;
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(syncs.send(user(jwt), linkId, syncId, body, tooLarge));
    }

    @Operation(summary = "동기화 끝내기",
            description = "이번 동기화에서 경로가 한 번도 오지 않은 이 연결의 노트에 externalMissing을 붙이고 lastSyncedAt을 지금으로 바꿉니다. 노트는 지우지 않습니다. "
                    + "이미 끝낸 동기화를 다시 끝내면 409 NOTE_LINK_SYNC_CONFLICT입니다.")
    @PostMapping("/api/note-links/{linkId}/syncs/{syncId}/finish")
    public ResponseEntity<NoteLinkResponse> finish(@AuthenticationPrincipal Jwt jwt, @PathVariable String linkId, @PathVariable String syncId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(links.finish(user(jwt), linkId, syncId));
    }

    private static UUID user(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }
}
