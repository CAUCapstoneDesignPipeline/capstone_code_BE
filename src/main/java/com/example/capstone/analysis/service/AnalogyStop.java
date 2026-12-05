package com.example.capstone.analysis.service;

/** 비슷한 개념 추천 흐름을 그 자리에서 멈춘다. reason은 실행 기록의 이유 코드(YIELDED·SUPERSEDED)다. */
public final class AnalogyStop extends RuntimeException {
    public static final String YIELDED = "YIELDED";
    public static final String SUPERSEDED = "SUPERSEDED";
    private final String reason;

    public AnalogyStop(String reason) {
        super("Analogy flow stopped: " + reason, null, false, false);
        this.reason = reason;
    }

    public String reason() { return reason; }
}
