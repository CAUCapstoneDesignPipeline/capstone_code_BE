package com.example.capstone.analysis.service;

import java.util.UUID;
import org.springframework.stereotype.Component;
import com.example.capstone.auth.service.DeveloperAccessService;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.repository.FeatureFlagRepository;

/**
 * 연결형 카드 플래그(link_cards)가 이 사용자에게 켜져 있는지 보는 한 자리. 단계는 analogy와 같다: 꺼짐 · 개발자 계정만 · 전체이고 행이 없으면 꺼진 것으로 본다.
 * FeatureFlagService에 이 플래그의 판정 메서드가 생기면 그 메서드를 부르도록 여기만 바꾼다. requireFor는 꺼졌을 때 예외를 던져 부르는 쪽 트랜잭션을
 * rollback-only로 만들므로 분석 작업의 게시 트랜잭션에서 쓰지 않고, 같은 규칙(FeatureFlagService.scopedEnabled)을 여기서 읽는다.
 */
@Component
public class LinkCardFlag {
    public static final String KEY="link_cards";
    private final FeatureFlagRepository flags;
    private final DeveloperAccessService access;

    public LinkCardFlag(FeatureFlagRepository flags,DeveloperAccessService access) { this.flags=flags;this.access=access; }

    public boolean enabled(UUID user) {
        FeatureFlag flag=flags.findById(KEY).orElse(null);
        if(flag==null || !flag.isEnabled()) return false;
        return FeatureFlag.AUDIENCE_ALL.equals(flag.getAudience()) || access.isDeveloper(user);
    }
}
