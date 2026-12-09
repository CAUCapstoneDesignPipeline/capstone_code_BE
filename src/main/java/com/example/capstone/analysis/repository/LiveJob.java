package com.example.capstone.analysis.repository;

/**
 * 물린 작업(#269)을 거르는 SQL 조각. 물린 작업은 요청 노트가 지워진 성공 작업이다.
 * 그 작업이 낸 추천 결과를 읽는 조회는 이 조각으로 거른다(사용자가 답한 주장은 조회마다 남긴다. 답과 검토 이력은 지우지 않는다).
 * 그래프 항목은 거르지 않는다. 같은 작업에 함께 든 다른 노트의 개념과 관계는 그 노트 혼자 추출한 것이라 계속 쓴다.
 */
public final class LiveJob {
    private LiveJob() { }

    /** 별칭 j의 작업이 성공했고 물리지 않았다. */
    public static String succeeded(String j) { return j+".status='succeeded' and "+j+".retracted_at is null"; }

    /** 별칭 j의 작업이 물리지 않았다(상태는 따지지 않는다). */
    public static String live(String j) { return j+".retracted_at is null"; }

    /** 결과 r을 낸 작업이 물리지 않았다. */
    public static String resultJobLive(String r) {
        return "not exists(select 1 from analysis_job rj where rj.id="+r+".job_id and rj.user_id="+r+".user_id and rj.retracted_at is not null)";
    }
}
