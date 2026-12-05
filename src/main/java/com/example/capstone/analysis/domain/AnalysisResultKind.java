package com.example.capstone.analysis.domain;

/** analysis_result.kind의 값. DB CHECK(V20의 analysis_result_kind)와 같은 목록이다. */
public final class AnalysisResultKind {
    /** 공유 키워드 경로로 만든 결과. */
    public static final String GRAPH = "graph";
    /** R1·R2 도출로 만든 결과. */
    public static final String DERIVATION = "derivation";
    /** 비슷한 개념 추천. 카드 내용은 analysis_analogy·analysis_analogy_item에 둔다. */
    public static final String ANALOGY = "analogy";

    private AnalysisResultKind() {
    }
}
