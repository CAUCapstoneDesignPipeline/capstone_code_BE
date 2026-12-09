package com.example.capstone.global.feature.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.auth.service.DeveloperAccessService;
import com.example.capstone.conversion.service.ConversionService;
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
 * 저장되지 않은 key는 꺼진 것으로 본다. 기존 플래그는 모든 사용자에게 같은 값이고, analogy, reminder, connections_home,
 * folder_link, login_tutorial, in_note_find, convert_handwriting, link_cards만 계정에 따라 다르다({@link #analogyEnabled(UUID)} 등).
 */
@Service
public class FeatureFlagService {
    private final FeatureFlagRepository flags;
    private final AppUserRepository users;
    private final DeveloperAccessService access;
    private final ObjectProvider<ConversionService> conversions;

    public FeatureFlagService(FeatureFlagRepository flags, AppUserRepository users, DeveloperAccessService access,
            ObjectProvider<ConversionService> conversions) {
        this.flags = flags;
        this.users = users;
        this.access = access;
        this.conversions = conversions;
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

    /** "찾은 연결" 첫 화면(connections_home)이 이 사용자에게 켜져 있는지. 단계별 규칙은 {@link #analogyEnabled(UUID)}와 같다. */
    @Transactional(readOnly = true)
    public boolean connectionsHomeEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.CONNECTIONS_HOME, userId);
    }

    /** 폴더 연결(folder_link)이 이 사용자에게 켜져 있는지. 단계별 규칙은 {@link #analogyEnabled(UUID)}와 같다. */
    @Transactional(readOnly = true)
    public boolean folderLinkEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.FOLDER_LINK, userId);
    }

    /** 로그인 튜토리얼(login_tutorial)이 이 사용자에게 켜져 있는지. 단계별 규칙은 {@link #analogyEnabled(UUID)}와 같다. */
    @Transactional(readOnly = true)
    public boolean loginTutorialEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.LOGIN_TUTORIAL, userId);
    }

    /** 노트 안에서 찾기(in_note_find)가 이 사용자에게 켜져 있는지. 단계별 규칙은 {@link #analogyEnabled(UUID)}와 같다. */
    @Transactional(readOnly = true)
    public boolean inNoteFindEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.IN_NOTE_FIND, userId);
    }

    /** 필기 변환(convert_handwriting)이 이 사용자에게 켜져 있는지. 단계별 규칙은 {@link #analogyEnabled(UUID)}와 같다. */
    @Transactional(readOnly = true)
    public boolean convertHandwritingEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.CONVERT_HANDWRITING, userId);
    }

    /** 연결형 카드(link_cards)가 이 사용자에게 켜져 있는지. 단계별 규칙은 {@link #analogyEnabled(UUID)}와 같다. */
    @Transactional(readOnly = true)
    public boolean linkCardsEnabled(UUID userId) {
        return scopedEnabled(FeatureFlag.LINK_CARDS, userId);
    }

    /** 계정별 플래그가 꺼져 있으면 그 기능의 API는 없는 경로처럼 404다({@link #require(String)}와 같은 응답). */
    @Transactional(readOnly = true)
    public void requireFor(String key, UUID userId) {
        if (!scopedEnabled(key, userId)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "사용할 수 없는 기능입니다.");
        }
    }

    private boolean scopedEnabled(String key, UUID userId) {
        FeatureFlag flag = flags.findById(key).orElse(null);
        if (flag == null || !flag.isEnabled()) {
            return false;
        }
        return FeatureFlag.AUDIENCE_ALL.equals(flag.getAudience()) || access.isDeveloper(userId);
    }

    /**
     * 계정별 플래그 값은 켜진 계정에만 true로 넣고, 꺼져 있으면 필드가 없도록 null로 둔다.
     * conversionEnabled는 계정이 아니라 서버 설정이며 변환을 시작할 수 있는 서버에서만 true다(POST /conversions가 503을 내지 않는 조건과 같다).
     */
    @Transactional(readOnly = true)
    public FeaturesResponse features(UUID userId) {
        return new FeaturesResponse(
                enabled(FeatureFlag.GRAPH_V2),
                enabled(FeatureFlag.GRAPH_V2_STARFIELD),
                enabled(FeatureFlag.GRAPH_V2_SAND),
                analogyEnabled(userId) ? Boolean.TRUE : null,
                reminderEnabled(userId) ? Boolean.TRUE : null,
                connectionsHomeEnabled(userId) ? Boolean.TRUE : null,
                folderLinkEnabled(userId) ? Boolean.TRUE : null,
                loginTutorialEnabled(userId) ? Boolean.TRUE : null,
                inNoteFindEnabled(userId) ? Boolean.TRUE : null,
                convertHandwritingEnabled(userId) ? Boolean.TRUE : null,
                conversionEnabled() ? Boolean.TRUE : null,
                linkCardsEnabled(userId) ? Boolean.TRUE : null);
    }

    private boolean conversionEnabled() {
        ConversionService service = conversions.getIfAvailable();
        return service != null && service.configured();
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
