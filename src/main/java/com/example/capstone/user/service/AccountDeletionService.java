package com.example.capstone.user.service;

import java.text.Normalizer;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.example.capstone.analysis.repository.DeveloperAnalysisResetRepository;
import com.example.capstone.conversion.service.SourceStorage;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.user.repository.AccountDeletionRepository;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 탈퇴(rules.md "삭제와 탈퇴"): 토큰의 사용자와 그 사용자의 모든 자료를 한 트랜잭션에서 지운다. 요청으로 사용자 id를 받지 않는다.
 * 확인 문구가 틀리면 사용자 행을 잠그기 전에 400으로 끝나 아무것도 지우지 않는다.
 * 사용자 행을 잠가 같은 사용자의 노트 저장·분석 접수와 순서를 맞춘다. 그 작업을 잡고 있던 분석·변환 worker는 lease 확인에서 멈춘다.
 * 탈퇴 뒤 이미 발급된 토큰은 인증 단계의 사용자 확인(AccountPresenceFilter)에서 401이다.
 */
@Service
public class AccountDeletionService {
    /** 사용자가 확인 창에 직접 입력해야 하는 문구. */
    public static final String CONFIRM = "계정 삭제";

    private final AppUserRepository users;
    private final DeveloperAnalysisResetRepository analysis;
    private final AccountDeletionRepository repository;
    private final SourceStorage storage;

    public AccountDeletionService(AppUserRepository users, DeveloperAnalysisResetRepository analysis,
            AccountDeletionRepository repository, SourceStorage storage) {
        this.users = users;
        this.analysis = analysis;
        this.repository = repository;
        this.storage = storage;
    }

    @Transactional
    public void delete(UUID userId, String confirm) {
        if (!confirmed(confirm)) {
            throw TextValidation.invalid("confirm", "invalid", "확인 문구를 정확히 입력하세요.");
        }
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다."));
        List<UUID> files = repository.sourceObjectKeys(userId);
        // 분석 결과와 검토 이력(추가 전용)은 계정의 분석 결과 초기화와 같은 순서로 지운다.
        analysis.reset(userId);
        repository.deleteRemaining(userId);
        // 저장소의 원본 파일은 행이 확실히 지워진 뒤에 지운다. 실패하면 남은 파일은 정리 작업(garbageCollect)이 참조가 없어 회수한다.
        if (!files.isEmpty()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    files.forEach(storage::delete);
                }
            });
        }
    }

    static boolean confirmed(String confirm) {
        return confirm != null && CONFIRM.equals(Normalizer.normalize(confirm.strip(), Normalizer.Form.NFC));
    }
}
