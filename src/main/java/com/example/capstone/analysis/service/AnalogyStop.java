package com.example.capstone.analysis.service;

/**
 * 비슷한 개념 추천을 그 자리에서 멈춘다. reason은 실행 기록의 이유 코드다. 추천 실행은 SUPERSEDED(그 노트의 더 새 분석 작업이 성공함)로 멈추고,
 * YIELDED는 색인 호출이 멈출 때만 쓴다: 한가할 때 채우기가 분석 작업에 양보할 때와, 추천 worker의 실행 앞 색인이 일반 분석이 도는 동안 임베딩을 다시 보내지 않거나
 * 서버가 내려가 멈출 때다(어느 쪽도 실패로 세지 않는다). docs #69부터 실행 기록에는 새로 생기지 않고 과거 기록에만 남는다.
 */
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
