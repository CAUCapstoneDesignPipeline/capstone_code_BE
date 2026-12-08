package com.example.capstone.reminder.service;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.repository.ReminderSenseRunRepository;

/**
 * 분석 작업의 완료 트랜잭션에서 그 노트의 다른 뜻 판정 실행을 대기로 만든다(docs #77, api/rules.md "판정 흐름"). AnalysisWorkService.complete가 부른다.
 * <ol>
 *   <li>판정 사용 설정(sense.decision.enabled)을 먼저 본다. 꺼져 있으면 여기서 끝나고 DB에 아무것도 묻거나 쓰지 않는다(플래그도 읽지 않고 savepoint도 만들지 않는다).</li>
 *   <li>켜져 있으면 노트 소유자의 reminder 플래그를 읽는다(비슷한 개념 추천의 플래그를 같은 트랜잭션에서 읽는 것과 같다). 꺼져 있으면 끝난다
 *       (그 계정의 노트로는 AI에 새 요청이 가지 않는다).</li>
 *   <li>둘 다 켜져 있으면 완료 트랜잭션의 JDBC 연결에 savepoint를 만들고 그 안에서 reminder_sense_run에 노트당 한 행을 UPSERT한다
 *       ({@link ReminderSenseRunRepository#enqueueInSavepoint}).</li>
 * </ol>
 * UPSERT가 실패하면 savepoint까지만 되돌리고 경고를 남긴 뒤 돌아온다. 그래서 대기 행만 포기되고 분석 완료는 그대로 커밋된다.
 * 이 프로젝트의 트랜잭션 매니저(JpaTransactionManager + Hibernate)는 PROPAGATION_NESTED를 지원하지 않아(NestedTransactionNotSupportedException) JDBC savepoint를
 * 직접 쓰고, Hibernate가 실패를 보고 트랜잭션을 rollback-only로 만들지 않게 이 SQL만 JPA를 거치지 않는다.
 * REQUIRES_NEW는 쓰지 않는다: 사용자 행을 잠근 바깥 트랜잭션과 교착하거나 연결을 하나 더 쓴다. UPSERT는 노트 행에서 골라 넣으므로 노트가 없으면 0행이고,
 * 판정 실행 쪽의 트랜잭션은 이 표의 행을 잡은 채 사용자 행을 기다리지 않으므로 교착에 빠지지 않는다(ReminderSenseRunRepository의 잠금 순서).
 */
@Service
public class ReminderSenseQueue {
    private static final Logger log = LoggerFactory.getLogger(ReminderSenseQueue.class);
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

    /** 완료 트랜잭션 안에서 부른다. job은 방금 완료한 분석 작업(추적용 값)이다. 대기 행 쓰기의 실패는 던지지 않는다. */
    public void enqueue(UUID user, UUID note, UUID job) {
        if (!enabled()) {
            return;
        }
        if (!features.reminderEnabled(user)) {
            return;
        }
        try {
            runs.enqueueInSavepoint(user, note, job);
        } catch (RuntimeException failure) {
            // 노트 내용은 남기지 않는다. 판정은 이 노트의 다음 분석이 끝날 때 다시 대기로 만든다.
            log.warn("다른 뜻 판정 대기 행을 만들지 못해 건너뛴다(분석 완료는 그대로): {} job={}", failure.getClass().getName(), job);
        }
    }
}
