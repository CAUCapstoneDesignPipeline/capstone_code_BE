package com.example.capstone.reminder.service;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.reminder.dto.request.ReminderDismissalRequest;
import com.example.capstone.reminder.dto.request.ReminderEventRequest;
import com.example.capstone.reminder.repository.ReminderDismissalRepository;
import com.example.capstone.reminder.repository.ReminderEventRepository;
import com.example.capstone.user.repository.AppUserRepository;

/** 전에 배운 내용 알림의 그만 보기와 열람 기록. 플래그 reminder가 이 계정에 꺼져 있으면 쓰지 않는다. */
@Service
public class ReminderService {
    private final FeatureFlagService features;
    private final AppUserRepository users;
    private final ReminderDismissalRepository dismissals;
    private final ReminderEventRepository events;

    public ReminderService(FeatureFlagService features, AppUserRepository users, ReminderDismissalRepository dismissals,
            ReminderEventRepository events) {
        this.features = features;
        this.users = users;
        this.dismissals = dismissals;
        this.events = events;
    }

    /** 꺼져 있으면 GET /graph/bridges가 꺼진 기능에 쓰는 응답과 같은 404다. 입력 검증보다 먼저 부른다. */
    @Transactional(readOnly = true)
    public void requireEnabled(UUID user) {
        if (!features.reminderEnabled(user)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "사용할 수 없는 기능입니다.");
        }
    }

    /** 이미 그만 보기로 한 키워드여도 같다(멱등). */
    @Transactional
    public void dismiss(UUID user, ReminderDismissalRequest request) {
        // 토큰이 살아 있는 동안 계정이 지워졌으면 외래 키 오류 대신 인증 오류로 답한다.
        if (!users.existsById(user)) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다.");
        }
        dismissals.add(user, request.keywordKey());
    }

    /** 같은 열람을 다시 보내면 한 건 더 기록한다. 두 노트 가운데 내 것이 아닌 것이 있으면 어느 쪽인지 알리지 않는 404다. */
    @Transactional
    public void record(UUID user, ReminderEventRequest request) {
        int added = events.add(UUID.randomUUID(), user, request.noteId(), request.sourceNoteId(), request.keywordKey(), request.type());
        if (added == 0) {
            throw new ApiException(ErrorCode.NOT_FOUND, "삭제된 노트입니다");
        }
    }
}
