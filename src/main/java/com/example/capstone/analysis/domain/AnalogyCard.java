package com.example.capstone.analysis.domain;

import java.util.List;
import java.util.UUID;

/**
 * 검사를 통과해 게시할 비슷한 개념 카드 하나. 흐름(worker)이 만들고 저장소가 analysis_result(kind=analogy)·
 * analysis_analogy·analysis_analogy_item 행으로 쓴다. a·b의 순서는 흐름이 정한 그대로이고(a가 분석한 노트의 문단),
 * 지문과 주장을 만들 때의 정렬은 저장소가 한다. 위치는 노트 본문 기준 UTF-16 code unit의 [start, end)다.
 */
public record AnalogyCard(Side a, Side b, String idea, String difference, double similarity, List<Item> items) {
    public AnalogyCard {
        items = List.copyOf(items);
    }

    /** 문단 한쪽. positionKey는 제목 경로·구역 순번·조각 번호로 만든 문단 위치 키, textSha256은 문단 글의 해시다. */
    public record Side(UUID noteId, int noteVersion, List<String> headingPath, String positionKey, String textSha256) {
        public Side {
            headingPath = List.copyOf(headingPath);
        }
    }

    /** 대응 항목 하나와 양쪽 근거. quote는 그 구간의 원문 그대로다. */
    public record Item(String aItem, String bItem, int aStartOffset, int aEndOffset, String aQuote,
            int bStartOffset, int bEndOffset, String bQuote) {
    }
}
