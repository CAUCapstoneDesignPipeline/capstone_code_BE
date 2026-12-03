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
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.dto.response.DeveloperFeatureResponse;
import com.example.capstone.global.feature.dto.response.FeaturesResponse;
import com.example.capstone.global.feature.repository.FeatureFlagRepository;
import com.example.capstone.user.domain.AppUser;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 기능 플래그 읽기와 바꾸기. 값은 모든 사용자에게 같고, 서버를 다시 띄우지 않아도 다음 요청부터 반영되도록
 * 요청마다 DB에서 읽는다(메모리 캐시 없음). 저장되지 않은 key는 꺼진 것으로 본다.
 */
@Service
public class FeatureFlagService {
    private final FeatureFlagRepository flags;
    private final AppUserRepository users;

    public FeatureFlagService(FeatureFlagRepository flags, AppUserRepository users) {
        this.flags = flags;
        this.users = users;
    }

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

    @Transactional(readOnly = true)
    public FeaturesResponse features() {
        return new FeaturesResponse(
                enabled(FeatureFlag.GRAPH_V2),
                enabled(FeatureFlag.GRAPH_V2_STARFIELD),
                enabled(FeatureFlag.GRAPH_V2_SAND));
    }

    @Transactional(readOnly = true)
    public List<DeveloperFeatureResponse> list() {
        List<FeatureFlag> all = flags.findAllByOrderByKeyAsc();
        Map<UUID, AppUser> by = new HashMap<>();
        users.findAllById(all.stream().map(FeatureFlag::getUpdatedBy).filter(Objects::nonNull).distinct().toList())
                .forEach(user -> by.put(user.getId(), user));
        return all.stream().map(flag -> response(flag, by.get(flag.getUpdatedBy()))).toList();
    }

    /** 같은 값으로 다시 보내도 바꾼 계정과 시각을 새로 기록한다. 없는 key는 404다. */
    @Transactional
    public DeveloperFeatureResponse change(UUID developer, String key, boolean enabled) {
        FeatureFlag flag = flags.lockByKey(key)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "없는 기능입니다."));
        flag.change(enabled, developer, Instant.now().truncatedTo(ChronoUnit.MICROS));
        flags.flush();
        return response(flag, users.findById(developer).orElse(null));
    }

    private static DeveloperFeatureResponse response(FeatureFlag flag, AppUser user) {
        var updatedBy = flag.getUpdatedBy() == null ? null
                : new DeveloperFeatureResponse.UpdatedBy(flag.getUpdatedBy(), user == null ? null : user.getEmail());
        return new DeveloperFeatureResponse(flag.getKey(), flag.isEnabled(), updatedBy, flag.getUpdatedAt());
    }
}
