package com.example.capstone.analysis.service;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.analysis.dto.response.AnalysisProgressResponse;
import com.example.capstone.analysis.repository.AnalysisProgressRepository;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.service.FeatureFlagService;

/**
 * 분석 진행 현황. "찾은 연결"(connections_home)이나 폴더 연결(folder_link) 가운데 하나라도 이 계정에 켜져 있어야 하고,
 * 둘 다 꺼져 있으면 없는 경로처럼 404다. AI가 꺼져 있어도 저장된 값으로 답한다.
 */
@Service
public class AnalysisProgressService {
    private final AnalysisProgressRepository progress;
    private final FeatureFlagService features;
    public AnalysisProgressService(AnalysisProgressRepository progress,FeatureFlagService features) { this.progress=progress;this.features=features; }
    @Transactional(readOnly=true)
    public AnalysisProgressResponse get(UUID user) {
        if(!features.connectionsHomeEnabled(user) && !features.folderLinkEnabled(user)) throw new ApiException(ErrorCode.NOT_FOUND,"사용할 수 없는 기능입니다.");
        return progress.progress(user);
    }
}
