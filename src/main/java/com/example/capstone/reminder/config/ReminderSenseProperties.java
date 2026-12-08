package com.example.capstone.reminder.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 다른 뜻 판정 실행(docs #77, api/rules.md "판정 흐름")의 BE 설정. 판정을 쓸지는 이 값이 아니라 기준 설정(reminder/criteria.json)의
 * sense.decision.enabled가 정한다. 그 값이 꺼져 있으면 여기 값은 쓰이지 않는다.
 * <ul>
 *   <li>callSeconds: AI 호출 하나의 제한(CAPSTONE_REMINDER_SENSE_CALL_SECONDS, 기본 35초). BE의 호출 자리를 기다린 시간이 든다. 1~35초로 둔다.</li>
 *   <li>maxPairs: 한 노트에서 한 번에 묻는 쌍 수(CAPSTONE_REMINDER_SENSE_MAX_PAIRS, 기본 40). 내부 계약의 한 요청 상한 40을 넘을 수 없다. 1~40으로 둔다.</li>
 *   <li>concurrency: 판정 호출의 동시 수(CAPSTONE_REMINDER_SENSE_CONCURRENCY, 기본 1). 분석용 AI 호출의 자리와 따로 센다. 1~4로 둔다.</li>
 *   <li>runLimit: 실행 하나의 마감(worker가 꺼낸 때부터, 계약 120초). 환경 변수로 넘기지 않으며 시험이 줄여 쓴다. 120초를 넘지 않는다.</li>
 *   <li>heartbeat: 살아 있다는 표시(임대 60초)를 늘리는 간격(계약 10초). 1~20초로 둔다.</li>
 * </ul>
 * 임대 길이(60초)와 대기로 되돌리는 횟수(2번)는 계약의 값이라 설정으로 두지 않는다.
 */
@ConfigurationProperties("capstone.reminder.sense")
public record ReminderSenseProperties(
        @DefaultValue("35") int callSeconds,
        @DefaultValue("40") int maxPairs,
        @DefaultValue("1") int concurrency,
        @DefaultValue("120s") Duration runLimit,
        @DefaultValue("10s") Duration heartbeat) {
    /** 내부 계약의 한 요청 쌍 수 상한. */
    public static final int CONTRACT_MAX_PAIRS = 40;
    /** 내부 계약의 BE 호출 제한. */
    public static final int CONTRACT_CALL_SECONDS = 35;
    /** 실행 하나의 마감(계약). */
    public static final Duration CONTRACT_RUN_LIMIT = Duration.ofSeconds(120);

    public Duration call() {
        return Duration.ofSeconds(Math.max(1, Math.min(callSeconds, CONTRACT_CALL_SECONDS)));
    }

    public int pairs() {
        return Math.max(1, Math.min(maxPairs, CONTRACT_MAX_PAIRS));
    }

    public int permits() {
        return Math.max(1, Math.min(concurrency, 4));
    }

    public Duration deadline() {
        if (runLimit == null || runLimit.compareTo(Duration.ofSeconds(1)) < 0) {
            return Duration.ofSeconds(1);
        }
        return runLimit.compareTo(CONTRACT_RUN_LIMIT) > 0 ? CONTRACT_RUN_LIMIT : runLimit;
    }

    public Duration heartbeatInterval() {
        if (heartbeat == null || heartbeat.compareTo(Duration.ofSeconds(1)) < 0) {
            return Duration.ofSeconds(1);
        }
        return heartbeat.compareTo(Duration.ofSeconds(20)) > 0 ? Duration.ofSeconds(20) : heartbeat;
    }
}
