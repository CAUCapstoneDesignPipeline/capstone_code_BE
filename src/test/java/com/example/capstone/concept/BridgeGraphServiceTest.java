package com.example.capstone.concept;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.concept.dto.response.BridgeGraphResponse;
import com.example.capstone.concept.service.BridgeGraphService;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.topic.dto.response.TopicListResponse;
import com.example.capstone.topic.dto.response.TopicResponse;
import com.example.capstone.topic.service.TopicService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 전체 그래프 v2 서비스: 최상위 주제로 올리기, 미분류, 주제 안 연결, 자르기 전 수. DB 없이 저장소 행을 직접 준다. */
class BridgeGraphServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final FeatureFlagService features = mock(FeatureFlagService.class);
    private final RecommendationRepository recommendations = mock(RecommendationRepository.class);
    private final TopicService topics = mock(TopicService.class);
    private final BridgeGraphService service = new BridgeGraphService(features, recommendations,
            mock(com.example.capstone.analysis.repository.AnalogyRecommendationRepository.class),
            mock(com.example.capstone.analysis.repository.LinkRecommendationRepository.class), topics, mapper);
    private final UUID user = UUID.randomUUID();
    private final UUID os = UUID.randomUUID(), db = UUID.randomUUID(), net = UUID.randomUUID();
    private final UUID memory = UUID.randomUUID(), virtual = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-12-01T00:00:00Z");

    private void hierarchy() {
        // 사이드바 순서: 데이터베이스(0), 운영체제(1), 네트워크(2). 운영체제 > 메모리 > 가상 메모리.
        when(topics.list(user)).thenReturn(new TopicListResponse(List.of(
                new TopicResponse(db, null, "데이터베이스", 0, 2, 1, null, null, now),
                new TopicResponse(memory, os, "메모리", 0, 3, null, null, null, now),
                new TopicResponse(virtual, memory, "가상 메모리", 0, 4, null, null, null, now),
                new TopicResponse(os, null, "운영체제", 1, 1, 2, null, null, now),
                new TopicResponse(net, null, "네트워크", 2, 0, 3, null, null, now)), 5));
    }

    @Test
    void 깊은_하위_주제도_최상위로_올리고_알고_있던_내용과_근거_소실도_그린다() {
        hierarchy();
        when(recommendations.bridges(user)).thenReturn(List.of(
                row(1, "understood", "2026-11-30T05:00:00+00:00", virtual, db),
                row(2, "confused", "2026-11-30T06:00:00+00:00", memory, virtual),
                row(3, "confused", "2026-11-30T07:00:00+09:00", null, db),
                row(4, "understood", "2026-11-30T04:00:00+00:00", null, null),
                row(5, "known", "2026-11-30T03:00:00+00:00", os, db),
                lost(6, "understood"), deleted(7, "confused"),
                missingSide(8, "a"), missingSide(9, "b")));
        when(recommendations.open(user)).thenReturn(List.of(
                open("pending", os, db), open("pending", db, os), open("pending", net, net), open("confused", os, db)));
        BridgeGraphResponse graph = service.bridges(user);

        assertEquals(List.of(db, os, net), graph.topics().stream().map(BridgeGraphResponse.Topic::id).toList());
        BridgeGraphResponse.Topic dbNode = graph.topics().get(0), osNode = graph.topics().get(1), netNode = graph.topics().get(2);
        assertEquals(2, dbNode.noteCount());
        assertEquals(8, osNode.noteCount());
        assertEquals(0, netNode.noteCount());
        assertEquals(List.of(4, 0, 1), List.of(dbNode.crossCount(), dbNode.internalCount(), dbNode.confusedCount()));
        assertEquals(List.of(3, 1, 1), List.of(osNode.crossCount(), osNode.internalCount(), osNode.confusedCount()));
        assertEquals(List.of(0, 0, 0), List.of(netNode.crossCount(), netNode.internalCount(), netNode.confusedCount()));
        assertEquals(new BridgeGraphResponse.Counts(5, 1, 1, 1), graph.unassigned());
        // 근거 소실은 그린 6과 노트가 지워져 그리지 못한 7을 모두 센다
        assertEquals(new BridgeGraphResponse.Summary(3, 2, 1, 2, 3), graph.summary());

        // 08:00Z(6) → 06:00Z(2) → 05:00Z(1) → 04:00Z(4) → 03:00Z(5) → 07:00+09:00=전날 22:00Z(3)
        assertEquals(List.of(id(6), id(2), id(1), id(4), id(5), id(3)), graph.bridges().stream().map(BridgeGraphResponse.Bridge::id).toList());
        assertTrue(graph.bridges().get(0).evidenceLost());
        assertFalse(graph.bridges().get(1).evidenceLost());
        assertEquals("known", graph.bridges().get(4).status());
        var inside = graph.bridges().get(1);
        assertFalse(inside.crossTopic());
        assertEquals(new BridgeGraphResponse.TopicRef(os.toString(), "운영체제"), inside.a().topic());
        assertEquals(inside.a().topic(), inside.b().topic());
        var unassigned = graph.bridges().get(3);
        assertEquals(new BridgeGraphResponse.TopicRef("none", "미분류"), unassigned.a().topic());
        assertFalse(unassigned.crossTopic());
        var cross = graph.bridges().get(5);
        assertTrue(cross.crossTopic());
        assertEquals("none", cross.a().topic().id());
        assertEquals(db.toString(), cross.b().topic().id());
        assertEquals(Instant.parse("2026-11-29T22:00:00Z"), cross.answeredAt());
        assertNull(cross.externalKnowledge());
        assertEquals("https://example.com/1", graph.bridges().get(2).externalKnowledge().sourceUrl());

        // 답 대기는 주제 쌍별 개수만. 두 방향은 한 쌍이고, 이해가 안 됨은 연결로 그리므로 세지 않는다
        assertEquals(2, graph.pending().size());
        var pair = graph.pending().stream().filter(BridgeGraphResponse.Pending::crossTopic).findFirst().orElseThrow();
        assertEquals(2, pair.count());
        assertTrue(pair.a().id().compareTo(pair.b().id()) < 0);
        assertEquals(java.util.Set.of(os.toString(), db.toString()), java.util.Set.of(pair.a().id(), pair.b().id()));
        var self = graph.pending().stream().filter(p -> !p.crossTopic()).findFirst().orElseThrow();
        assertEquals(new BridgeGraphResponse.TopicRef(net.toString(), "네트워크"), self.a());
        assertEquals(1, self.count());
    }

    @Test
    void 연결은_최대_500개이고_수는_자르기_전_전체다() {
        hierarchy();
        var rows = new ArrayList<JsonNode>();
        // 같은 시각 600개(id 순으로 정렬), 그 가운데 처음 300개는 이해 안 됨.
        for (int i = 0; i < 600; i++) rows.add(row(i, i < 300 ? "confused" : "understood", "2026-11-30T00:00:00Z", os, db));
        rows.add(row(1000, "understood", "2026-11-30T00:00:01Z", db, db));
        when(recommendations.bridges(user)).thenReturn(rows);
        BridgeGraphResponse graph = service.bridges(user);

        assertEquals(BridgeGraphService.LIMIT, graph.bridges().size());
        assertEquals(id(1000), graph.bridges().getFirst().id());
        var rest = graph.bridges().subList(1, graph.bridges().size()).stream().map(b -> b.id().toString()).toList();
        assertEquals(rest.stream().sorted().toList(), rest);
        assertEquals(new BridgeGraphResponse.Summary(301, 300, 0, 0, 0), graph.summary());
        assertTrue(graph.pending().isEmpty());
        BridgeGraphResponse.Topic dbNode = graph.topics().get(0), osNode = graph.topics().get(1);
        assertEquals(List.of(600, 1, 300), List.of(dbNode.crossCount(), dbNode.internalCount(), dbNode.confusedCount()));
        assertEquals(List.of(600, 0, 300), List.of(osNode.crossCount(), osNode.internalCount(), osNode.confusedCount()));
    }

    @Test
    void 지워진_주제를_가리키면_미분류로_본다() {
        hierarchy();
        when(recommendations.bridges(user)).thenReturn(List.of(row(1, "understood", "2026-11-30T00:00:00Z", UUID.randomUUID(), net)));
        var bridge = service.bridges(user).bridges().getFirst();
        assertEquals("none", bridge.a().topic().id());
        assertEquals(net.toString(), bridge.b().topic().id());
    }

    @Test
    void 플래그가_꺼져_있으면_조회하지_않고_404다() {
        doThrow(new ApiException(ErrorCode.NOT_FOUND, "사용할 수 없는 기능입니다.")).when(features).require(any());
        var error = assertThrows(ApiException.class, () -> service.bridges(user));
        assertEquals(ErrorCode.NOT_FOUND, error.errorCode());
        verify(recommendations, never()).bridges(any());
        verify(topics, never()).list(any());
    }

    private static UUID id(int n) { return UUID.nameUUIDFromBytes(("bridge-" + n).getBytes()); }

    private ObjectNode row(int n, String action, String answeredAt, UUID aTopic, UUID bTopic) {
        ObjectNode row = mapper.createObjectNode();
        row.put("id", id(n).toString()).put("action", action).put("answeredAt", answeredAt).put("revision", 1).put("intact", true).put("conclusion", "결론" + n);
        row.put("aExists", true).put("bExists", true);
        row.putArray("relatedKeywords").add("키워드" + n);
        row.set("a", evidence("가" + n));
        row.put("aTopicId", aTopic == null ? null : aTopic.toString());
        row.set("b", evidence("나" + n));
        row.put("bTopicId", bTopic == null ? null : bTopic.toString());
        if (n == 1) row.putObject("externalKnowledge").put("summary", "요약").put("sourceUrl", "https://example.com/1");
        else row.putNull("externalKnowledge");
        return row;
    }

    private ObjectNode evidence(String title) {
        ObjectNode e = mapper.createObjectNode();
        e.put("noteId", UUID.randomUUID().toString()).put("noteTitle", title).put("noteVersion", 0).put("startOffset", 0).put("endOffset", 5).put("quote", "근거 문장");
        return e;
    }

    private ObjectNode lost(int n, String action) { return row(n, action, "2026-11-30T08:00:00Z", os, db).put("intact", false); }

    /** 근거 노트 a가 지워진 답한 추천. 근거 문장도 함께 사라진다 */
    private ObjectNode deleted(int n, String action) { return lost(n, action).put("aExists", false); }

    /** 답할 수 있는 추천({@link RecommendationRepository#open})의 행. 그래프는 status와 두 주제만 읽는다 */
    private ObjectNode open(String status, UUID aTopic, UUID bTopic) {
        return open(status, aTopic, bTopic, UUID.randomUUID(), UUID.randomUUID());
    }

    /** 근거 노트 두 개를 정한 답할 수 있는 추천의 행 */
    private ObjectNode open(String status, UUID aTopic, UUID bTopic, UUID aNote, UUID bNote) {
        ObjectNode row = mapper.createObjectNode().put("id", UUID.randomUUID().toString()).put("status", status)
                .put("aTopicId", aTopic.toString()).put("bTopicId", bTopic.toString());
        row.putObject("a").put("noteId", aNote.toString()).put("noteTitle", "노트 " + aNote.toString().substring(0, 4));
        row.putObject("b").put("noteId", bNote.toString()).put("noteTitle", "노트 " + bNote.toString().substring(0, 4));
        return row;
    }

    @Test
    void 답_대기는_노트_쌍별로도_세고_합은_주제_쌍별_수와_같다() {
        hierarchy();
        UUID p = UUID.randomUUID(), q = UUID.randomUUID(), r = UUID.randomUUID();
        when(recommendations.open(user)).thenReturn(List.of(
                open("pending", os, db, p, q), open("pending", db, os, q, p), open("pending", os, os, p, r), open("confused", os, db, p, q)));
        BridgeGraphResponse graph = service.bridges(user);
        assertEquals(2, graph.pendingNotes().size());
        var pq = graph.pendingNotes().stream().filter(x -> x.count() == 2).findFirst().orElseThrow();
        assertEquals(java.util.Set.of(p, q), java.util.Set.of(pq.a().noteId(), pq.b().noteId()));
        assertTrue(pq.a().noteId().toString().compareTo(pq.b().noteId().toString()) < 0);
        // 노트의 주제도 함께 온다. 두 방향으로 온 같은 쌍은 하나다
        assertEquals(pq.a().noteId().equals(p) ? os.toString() : db.toString(), pq.a().topic().id());
        assertEquals(graph.summary().pending(), graph.pendingNotes().stream().mapToInt(BridgeGraphResponse.PendingNotes::count).sum());
        assertEquals(graph.pending().stream().mapToInt(BridgeGraphResponse.Pending::count).sum(),
                graph.pendingNotes().stream().mapToInt(BridgeGraphResponse.PendingNotes::count).sum());
    }

    private ObjectNode missingSide(int n, String side) {
        ObjectNode row = row(n, "understood", "2026-11-30T09:00:00Z", os, db);
        row.putNull(side);
        return row;
    }
}
