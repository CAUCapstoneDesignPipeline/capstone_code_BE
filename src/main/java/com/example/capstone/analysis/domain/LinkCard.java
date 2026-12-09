package com.example.capstone.analysis.domain;

import java.util.List;
import java.util.UUID;

/**
 * 확인을 통과해 게시할 연결형 카드 하나. 실행 흐름이 만들고 저장소가 analysis_result(kind=link)와 근거 행으로 쓴다.
 * a는 분석한 노트의 문장, b는 다른 노트의 문장이다. 위치는 노트 본문 기준 UTF-16 code unit의 [start, end)다.
 */
public record LinkCard(Side a, Side b, String conclusion, Source source, String reach, List<String> warnings, String pairFingerprint) {
    public LinkCard {
        warnings = List.copyOf(warnings);
    }

    /** 근거 문장 한쪽. quote는 그 구간의 원문 그대로다. */
    public record Side(UUID noteId, int noteVersion, int startOffset, int endOffset, String quote) {
    }

    /** 카드의 첫 웹 출처. 출처가 없으면 카드의 source는 null이다. */
    public record Source(String summary, String url) {
    }
}
