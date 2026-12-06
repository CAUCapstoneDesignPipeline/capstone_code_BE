package com.example.capstone.global.feature.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.auth.service.DeveloperAccessService;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.dto.response.DeveloperFeatureResponse;
import com.example.capstone.global.feature.dto.response.FeaturesResponse;
import com.example.capstone.global.feature.repository.FeatureFlagRepository;
import com.example.capstone.user.domain.AppUser;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 기능 플래그 읽기와 바꾸기. 서버를 다시 띄우지 않아도 다음 요청부터 반영되도록 요청마다 DB에서 읽는다(메모리 캐시 없음).
 * 저장되지 않은 key는 꺼진 것으로 본다. 기존 플래그는 모든 사용자에게 같은 값이고, analogy와 reminder만 계정에 따라 다르다
 * ({@link #analogyEnabled(UUID)}, {@link #reminderEnabled(UUID)}).
 */
@Service
public class FeatureFlagService {
    private final FeatureFlagRepository flags;
    private final AppUserRepository users;
    private final DeveloperAccessService access;

    public FeatureFlagService(FeatureFlagRepository flags, AppUserRepository users, DeveloperAccessService access) {
        this.flags = flags;
        this.users = users;
        this.access = access;
    }

    /** 모든 사용자에게 같은 플래그의 값. analogy·reminder는 범위를 보지 않으므로 {@link #analogyEnabled(UUID)}·{@link #reminderEnabled(UUID)}를 쓴다. */
    @Transactional(readOnly = true)
    public boolean enabled(String key) {
        return flags.enabled(key).orElse(false);
    }

    /** 꺼져 있으면 그 기능의 API는 없는 경로처럼 404다. */
    @Transactional(readOnly = true)
    public void require(String key) {
        if (!enabled(key)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "사용할 수 없는 기능입니다.");
        }
    }

    /**
     * 비슷한 개념 추천이 이 사용자에게 켜져 있는지. 꺼짐이면 false, 개발자 계정만 단계면 개발자 계정에만 true, 전체 단계면 true다.
     * 행이 없으면 꺼진 것으로 본다.
     */
    @Transactional(readOnly = true)
    public boolean analogyEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.ANALOGY, userId);
    }

    /** 전에 배운 내용 알림이 이 사용자에게 켜져 있는지. 단계별 규칙은 {@link #analogyEnabled(UUID)}와 같다. */
    @Transactional(readOnly = true)
    public boolean reminderEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.REMINDER, userId);
    }

    private boolean scopedEnabled(String key, UUID userId) {
        FeatureFlag flag = flags.findById(key).orElse(null);
        if (flag == null || !flag.isEnabled()) {
            return false;
        }
        return FeatureFlag.AUDIENCE_ALL.equals(flag.getAudience()) || access.isDeveloper(userId);
    }

    /** analogyEnabled·reminderEnabled는 켜진 계정에만 true로 넣고, 꺼져 있으면 필드가 없도록 null로 둔다. */
    @Transactional(readOnly = true)
    public FeaturesResponse features(UUID userId) {
        return new FeaturesResponse(
                enabled(FeatureFlag.GRAPH_V2),
                enabled(FeatureFlag.GRAPH_V2_STARFIELD),
                enabled(FeatureFlag.GRAPH_V2_SAND),
                analogyEnabled(userId) ? Boolean.TRUE : null,
                reminderEnabled(userId) ? Boolean.TRUE : null);
    }

    /** 저장된 플래그가 아니면 {@link #change}와 같은 404다. */
    @Transactional(readOnly = true)
    public void requireFlag(String key) {
        if (!flags.existsById(key)) {
            throw missing();
        }
    }

    @Transactional(readOnly = true)
    public List<DeveloperFeatureResponse> list() {
        List<FeatureFlag> all = flags.findAllByOrderByKeyAsc();
        Map<UUID, AppUser> by = new HashMap<>();
        users.findAllById(all.stream().map(FeatureFlag::getUpdatedBy).filter(Objects::nonNull).distinct().toList())
                .forEach(user -> by.put(user.getId(), user));
        return all.stream().map(flag -> response(flag, by.get(flag.getUpdatedBy()))).toList();
    }

    /**
     * 같은 값으로 다시 보내도 바꾼 계정과 시각을 새로 기록한다. 없는 key는 404다.
     * audience는 범위를 정하는 플래그에만 오며(컨트롤러가 확인한다) null이면 저장된 값을 둔다. 끌 때는 developers로 되돌린다.
     */
    @Transactional
    public DeveloperFeatureResponse change(UUID developer, String key, boolean enabled, String audience) {
        FeatureFlag flag = flags.lockByKey(key).orElseThrow(FeatureFlagService::missing);
        flag.change(enabled, audience, developer, Instant.now().truncatedTo(ChronoUnit.MICROS));
        flags.flush();
        return response(flag, users.findById(developer).orElse(null));
    }

    private static ApiException missing() {
        return new ApiException(ErrorCode.NOT_FOUND, "없는 기능입니다.");
    }

    private static DeveloperFeatureResponse response(FeatureFlag flag, AppUser user) {
        var updatedBy = flag.getUpdatedBy() == null ? null
                : new DeveloperFeatureResponse.UpdatedBy(flag.getUpdatedBy(), user == null ? null : user.getEmail());
        String audience = FeatureFlag.scoped(flag.getKey()) ? flag.getAudience() : null;
        return new DeveloperFeatureResponse(flag.getKey(), flag.isEnabled(), audience, updatedBy, flag.getUpdatedAt());
    }
}
