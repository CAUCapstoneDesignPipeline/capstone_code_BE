package com.example.capstone.reminder.service;

import java.util.UUID;
import org.springframework.stereotype.Service;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.repository.ReminderSenseRunRepository;

/**
 * 분석 작업의 완료 트랜잭션에서 그 노트의 다른 뜻 판정 실행을 대기로 만든다(docs #77, api/rules.md "판정 흐름"). AnalysisWorkService.complete가 부른다.
 * <ol>
 *   <li>판정 사용 설정(sense.decision.enabled)을 먼저 본다. 꺼져 있으면 여기서 끝나고 DB에 아무것도 묻거나 쓰지 않는다(플래그도 읽지 않는다).</li>
 *   <li>켜져 있으면 노트 소유자의 reminder 플래그를 읽는다. 꺼져 있으면 끝난다(그 계정의 노트로는 AI에 새 요청이 가지 않는다).</li>
 *   <li>둘 다 켜져 있으면 reminder_sense_run에 노트당 한 행을 UPSERT한다.</li>
 * </ol>
 * UPSERT는 노트 행에서 골라 넣으므로 노트가 없으면 0행이고 외래 키 오류가 나지 않는다. 완료 트랜잭션은 사용자 행을 먼저 잠근 상태이고,
 * 판정 실행 쪽의 트랜잭션은 이 표의 행을 잡은 채 사용자 행을 기다리지 않으므로 이 UPSERT가 교착에 빠지지 않는다(ReminderSenseRunRepository의 잠금 순서).
 */
@Service
public class ReminderSenseQueue {
    private final ReminderCriteria criteria;
    private final FeatureFlagService features;
    private final ReminderSenseRunRepository runs;

    public ReminderSenseQueue(ReminderCriteria criteria, FeatureFlagService features, ReminderSenseRunRepository runs) {
        this.criteria = criteria;
        this.features = features;
        this.runs = runs;
    }

    /** 판정 사용 설정이 켜져 있는가(설정 파일의 값, DB를 보지 않는다). */
    public boolean enabled() {
        return criteria.config().senseDecision().enabled();
    }

    /** 완료 트랜잭션 안에서 부른다. job은 방금 완료한 분석 작업(추적용 값)이다. 대기로 만들었으면 true. */
    public boolean enqueue(UUID user, UUID note, UUID job) {
        if (!enabled()) {
            return false;
        }
        if (!features.reminderEnabled(user)) {
            return false;
        }
        return runs.enqueue(user, note, job) == 1;
    }
}
