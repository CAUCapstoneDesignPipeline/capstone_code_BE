package com.example.capstone.concept.service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.repository.AnalogyRecommendationRepository;
import com.example.capstone.analysis.repository.LinkRecommendationRepository;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.candidate.dto.response.RecommendationResponse;
import com.example.capstone.candidate.service.RecommendationService;
import com.example.capstone.concept.dto.response.BridgeGraphResponse;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Bridge;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Counts;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.NoteRef;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Pending;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.PendingNotes;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Side;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Summary;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.TopicRef;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.topic.dto.response.TopicListResponse;
import com.example.capstone.topic.service.TopicService;

/**
 * 전체 그래프 v2(설계서 6장). 답한 추천과 답 대기 추천을 최상위 주제 사이의 연결로 묶는다.
 * <ul>
 *   <li>답한 추천({@link RecommendationRepository#bridges})은 이해함·이해 안 됨·알고 있던 내용 모두 연결이 된다.
 *       근거 문장이 지금 본문에 없으면 evidenceLost로 표시해 남긴다. 근거 노트가 지워져 주제를 알 수 없으면 그리지 않고
 *       summary.evidenceLost에만 센다.</li>
 *   <li>답 대기 추천({@link RecommendationRepository#open}의 status=pending)은 결론 없이 주제 쌍별 개수(pending)와
 *       노트 쌍별 개수(pendingNotes)로만 준다. 노트 쌍은 그래프가 주제를 펼쳐 이어진 노트를 그릴 때 쓴다. 둘 다 주장 하나를 하나로 센다.</li>
 *   <li>근거 노트의 주제는 지금 그 노트가 속한 주제의 최상위 주제다. 주제 계층은 사이드바와 같은 목록을 한 번 읽어 올린다.</li>
 *   <li>수는 전부 센 뒤에 bridges를 answeredAt 최신순(같으면 id 순)으로 {@link #LIMIT}개까지 자른다.</li>
 *   <li>비슷한 개념 추천({@link AnalogyRecommendationRepository})은 이 사용자에게 기능이 켜져 있을 때만 같은 규칙으로 넣고
 *       연결에 kind·analogy를 준다. 꺼져 있으면 그 추천에 답해서 생긴 선과 표시를 모두 뺀다. 기존 추천을 읽는 조회가 종류로 거르므로
 *       꺼진 계정은 비슷한 개념 카드가 없을 때와 같다.</li>
 *   <li>연결형 카드({@link LinkRecommendationRepository})도 같은 방식으로 기능 플래그 link_cards가 켜진 사용자에게만 넣고 연결에 kind·link를 준다.
 *       kind는 두 기능 가운데 하나라도 켜진 사용자에게 모든 연결에 온다.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class BridgeGraphService {
    public static final int LIMIT = 500;
    private final FeatureFlagService features;
    private final RecommendationRepository recommendations;
    private final AnalogyRecommendationRepository analogies;
    private final LinkRecommendationRepository links;
    private final TopicService topics;
    private final ObjectMapper mapper;

    public BridgeGraphService(FeatureFlagService features, RecommendationRepository recommendations, AnalogyRecommendationRepository analogies,
            LinkRecommendationRepository links, TopicService topics, ObjectMapper mapper) {
        this.features = features;
        this.recommendations = recommendations;
        this.analogies = analogies;
        this.links = links;
        this.topics = topics;
        this.mapper = mapper;
    }

    public BridgeGraphResponse bridges(UUID user) {
        features.require(FeatureFlag.GRAPH_V2);
        boolean analogy = features.analogyEnabled(user), link = features.linkCardsEnabled(user), kinds = analogy || link;
        TopicListResponse list = topics.list(user);
        TopicHierarchy hierarchy = new TopicHierarchy(list.topics());
        var tally = new HashMap<String, int[]>();
        var bridges = new ArrayList<Bridge>();
        int understood = 0, confused = 0, known = 0, evidenceLost = 0;
        var answered = new ArrayList<>(recommendations.bridges(user));
        if (analogy) answered.addAll(analogies.bridges(user));
        if (link) answered.addAll(links.bridges(user));
        for (JsonNode row : answered) {
            boolean lost = !row.path("intact").asBoolean();
            if (lost) evidenceLost++;
            if (!row.path("a").isObject() || !row.path("b").isObject()) continue;
            // 근거 노트가 지워지면 노트의 주제를 알 수 없어 미분류로 잘못 그리게 된다. 수에만 남긴다.
            if (!row.path("aExists").asBoolean() || !row.path("bExists").asBoolean()) continue;
            String action = row.path("action").asString();
            Side a = new Side(hierarchy.top(row.path("aTopicId")), RecommendationService.evidence(row.path("a")));
            Side b = new Side(hierarchy.top(row.path("bTopicId")), RecommendationService.evidence(row.path("b")));
            boolean isConfused = "confused".equals(action);
            switch (action) {
                case "confused" -> confused++;
                case "known" -> known++;
                default -> understood++;
            }
            String ta = a.topic().id(), tb = b.topic().id();
            if (ta.equals(tb)) {
                count(tally, ta, 1, isConfused);
            } else {
                count(tally, ta, 0, isConfused);
                count(tally, tb, 0, isConfused);
            }
            var external = row.path("externalKnowledge");
            boolean analogous = row.path("analogy").isObject(), linked = row.path("link").isObject();
            bridges.add(new Bridge(UUID.fromString(row.path("id").asString()), row.path("revision").asInt(), action,
                    OffsetDateTime.parse(row.path("answeredAt").asString()).toInstant(), row.path("conclusion").asString(),
                    row.path("relatedKeywords").valueStream().map(JsonNode::asString).toList(), a, b,
                    external.isObject() ? new RecommendationResponse.ExternalKnowledge(external.path("summary").asString(), external.path("sourceUrl").asString()) : null,
                    !ta.equals(tb), lost, kinds ? (analogous ? "analogy" : linked ? "link" : "conclusion") : null,
                    analogy && analogous ? mapper.treeToValue(row.path("analogy"), RecommendationResponse.Analogy.class) : null,
                    link && linked ? mapper.treeToValue(row.path("link"), RecommendationResponse.Link.class) : null));
        }
        bridges.sort(Comparator.comparing(Bridge::answeredAt).reversed().thenComparing(bridge -> bridge.id().toString()));
        var pending = new TreeMap<String, Pending>();
        var pendingNotes = new TreeMap<String, PendingNotes>();
        int pendingTotal = 0;
        var open = new ArrayList<>(recommendations.open(user));
        if (analogy) open.addAll(analogies.open(user));
        if (link) open.addAll(links.open(user));
        for (JsonNode row : open) {
            if (!"pending".equals(row.path("status").asString())) continue;
            TopicRef a = hierarchy.top(row.path("aTopicId")), b = hierarchy.top(row.path("bTopicId"));
            if (a.id().compareTo(b.id()) > 0) {
                TopicRef swap = a;
                a = b;
                b = swap;
            }
            pending.merge(a.id() + "~" + b.id(), new Pending(a, b, 1, !a.id().equals(b.id())),
                    (x, y) -> new Pending(x.a(), x.b(), x.count() + 1, x.crossTopic()));
            NoteRef na = note(row.path("a"), hierarchy.top(row.path("aTopicId"))), nb = note(row.path("b"), hierarchy.top(row.path("bTopicId")));
            if (na.noteId().toString().compareTo(nb.noteId().toString()) > 0) {
                NoteRef swap = na;
                na = nb;
                nb = swap;
            }
            pendingNotes.merge(na.noteId() + "~" + nb.noteId(), new PendingNotes(na, nb, 1),
                    (x, y) -> new PendingNotes(x.a(), x.b(), x.count() + 1));
            pendingTotal++;
        }
        var nodes = hierarchy.roots.stream().map(topic -> {
            int[] c = tally.getOrDefault(topic.id().toString(), new int[3]);
            return new BridgeGraphResponse.Topic(topic.id(), topic.name(), hierarchy.subtreeNotes(topic.id()), c[0], c[1], c[2]);
        }).toList();
        int[] none = tally.getOrDefault(TopicGraphService.UNASSIGNED, new int[3]);
        return new BridgeGraphResponse(nodes, new Counts(list.unassignedNoteCount(), none[0], none[1], none[2]),
                List.copyOf(bridges.subList(0, Math.min(LIMIT, bridges.size()))), List.copyOf(pending.values()), List.copyOf(pendingNotes.values()),
                new Summary(understood, confused, known, evidenceLost, pendingTotal));
    }

    private static NoteRef note(JsonNode evidence, TopicRef topic) {
        return new NoteRef(UUID.fromString(evidence.path("noteId").asString()), evidence.path("noteTitle").asString(), topic);
    }

    /** slot 0은 crossCount, 1은 internalCount. 이해 안 됨이면 confusedCount(2)도 하나 올린다. */
    private static void count(Map<String, int[]> tally, String topic, int slot, boolean confused) {
        int[] c = tally.computeIfAbsent(topic, ignored -> new int[3]);
        c[slot]++;
        if (confused) c[2]++;
    }
}
