package com.example.capstone.reminder.controller;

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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.reminder.dto.request.ReminderDismissalRequest;
import com.example.capstone.reminder.dto.request.ReminderEventRequest;
import com.example.capstone.reminder.dto.response.NoteRemindersResponse;
import com.example.capstone.reminder.service.ReminderService;

@RestController
@Tag(name = "알림")
@SecurityRequirement(name = "bearerAuth")
public class ReminderController {
    private final ReminderService service;
    private final ObjectMapper mapper;

    public ReminderController(ReminderService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @Operation(summary = "노트의 \"전에 배운 내용\" 표시",
            description = "이 노트의 키워드 가운데 최상위 주제가 다른 예전 노트가 이미 설명한 것을 최대 5개, 보여 줄 순서로 줍니다. "
                    + "저장된 분석 결과와 노트 본문에서 요청할 때마다 계산하며 AI 서버를 부르지 않습니다. 그만 보기로 고른 키워드는 오지 않습니다. "
                    + "확인 순서는 인증, 노트 소유, 플래그입니다. 없거나 다른 사용자의 노트는 플래그와 상관없이 노트 조회와 같은 404입니다. "
                    + "기능 플래그 reminder가 이 계정에 꺼져 있거나 아직 분석된 적이 없는 노트는 200에 noteVersion null, items 빈 배열입니다. "
                    + "본문 계산이 시간 상한을 넘으면 오류 대신 200에 noteVersion은 그대로, items 빈 배열입니다.")
    @GetMapping("/api/notes/{noteId}/reminders")
    public ResponseEntity<NoteRemindersResponse> list(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID noteId) {
        NoteRemindersResponse body = service.list(UUID.fromString(jwt.getSubject()), noteId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @Operation(summary = "키워드 그만 보기",
            description = "사용자 단위로 기록하며 같은 키워드를 다시 보내도 204입니다. keywordKey는 서버가 다시 정규화해 저장합니다. "
                    + "확인 순서는 인증, 플래그, 입력 검증입니다. 기능 플래그 reminder가 이 계정에 꺼져 있으면 본문이 틀려도 404이고, "
                    + "켜져 있을 때 keywordKey가 없거나 정규화한 뒤 1~200자가 아니면 400입니다.")
    @PostMapping("/api/reminders/dismissals")
    public ResponseEntity<Void> dismiss(@AuthenticationPrincipal Jwt jwt, @RequestBody(required = false) String body) {
        UUID user = UUID.fromString(jwt.getSubject());
        // 플래그 확인이 입력 검증보다 먼저다. 본문은 그 뒤에 직접 읽는다.
        service.requireEnabled(user);
        service.dismiss(user, ReminderDismissalRequest.parse(body, mapper));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @Operation(summary = "표시 열람 기록",
            description = "표시를 눌러 작은 창을 열었거나(opened) 그 창의 \"노트 열기\"로 예전 노트로 갔음(navigated)을 기록합니다. "
                    + "같은 열람을 여러 번 보내면 보낸 만큼 기록합니다. 확인 순서는 인증, 플래그, 입력 검증, 노트 소유입니다. "
                    + "기능 플래그 reminder가 이 계정에 꺼져 있으면 본문이 틀려도 404이고, 켜져 있을 때 필드가 없거나 형식이 맞지 않으면 400입니다. "
                    + "noteId·sourceNoteId 가운데 없는 노트나 다른 사용자의 노트가 있으면 어느 쪽인지 알리지 않는 404이며 기록하지 않습니다.")
    @PostMapping("/api/reminders/events")
    public ResponseEntity<Void> record(@AuthenticationPrincipal Jwt jwt, @RequestBody(required = false) String body) {
        UUID user = UUID.fromString(jwt.getSubject());
        service.requireEnabled(user);
        service.record(user, ReminderEventRequest.parse(body, mapper));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
