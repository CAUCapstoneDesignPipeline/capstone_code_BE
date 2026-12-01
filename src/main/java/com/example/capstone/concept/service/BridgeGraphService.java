package com.example.capstone.concept.service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.candidate.dto.response.RecommendationResponse;
import com.example.capstone.concept.dto.response.BridgeGraphResponse;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Bridge;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Counts;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Side;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.Summary;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.TopicRef;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.topic.dto.response.TopicListResponse;
import com.example.capstone.topic.dto.response.TopicResponse;
import com.example.capstone.topic.service.TopicService;

/**
 * 전체 그래프 v2(설계서 6장). 답한 추천을 최상위 주제 사이의 연결로 묶는다.
 * <ul>
 *   <li>어떤 추천을 연결로 줄지는 {@link RecommendationRepository#bridges}의 행과 아래 규칙으로 정한다:
 *       known은 summary.known에만, 가장 새 결과가 evidence_lost인 understood·confused는 summary.evidenceLost에만 센다.
 *       근거 a·b 가운데 하나라도 없는 행은 그릴 수 없어 어디에도 넣지 않는다.</li>
 *   <li>근거 노트의 주제는 지금 그 노트가 속한 주제의 최상위 주제다. 주제 계층은 사이드바와 같은 목록을 한 번 읽어 올린다.</li>
 *   <li>수는 전부 센 뒤에 bridges를 answeredAt 최신순(같으면 id 순)으로 {@link #LIMIT}개까지 자른다.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class BridgeGraphService {
    public static final int LIMIT = 500;
    private static final TopicRef UNASSIGNED = new TopicRef(TopicGraphService.UNASSIGNED, "미분류");
    private final FeatureFlagService features;
    private final RecommendationRepository recommendations;
    private final TopicService topics;

    public BridgeGraphService(FeatureFlagService features, RecommendationRepository recommendations, TopicService topics) {
        this.features = features;
        this.recommendations = recommendations;
        this.topics = topics;
    }

    public BridgeGraphResponse bridges(UUID user) {
        features.require(FeatureFlag.GRAPH_V2);
        TopicListResponse list = topics.list(user);
        Hierarchy hierarchy = new Hierarchy(list.topics());
        var tally = new HashMap<String, int[]>();
        var bridges = new ArrayList<Bridge>();
        int understood = 0, confused = 0, known = 0, evidenceLost = 0;
        for (JsonNode row : recommendations.bridges(user)) {
            String action = row.path("action").asString();
            if ("known".equals(action)) {
                known++;
                continue;
            }
            if ("evidence_lost".equals(row.path("freshness").asString())) {
                evidenceLost++;
                continue;
            }
            if (!row.path("a").isObject() || !row.path("b").isObject()) continue;
            Side a = new Side(hierarchy.top(row.path("aTopicId")), evidence(row.path("a")));
            Side b = new Side(hierarchy.top(row.path("bTopicId")), evidence(row.path("b")));
            boolean isConfused = "confused".equals(action);
            if (isConfused) confused++;
            else understood++;
            String ta = a.topic().id(), tb = b.topic().id();
            if (ta.equals(tb)) {
                count(tally, ta, 1, isConfused);
            } else {
                count(tally, ta, 0, isConfused);
                count(tally, tb, 0, isConfused);
            }
            var external = row.path("externalKnowledge");
            bridges.add(new Bridge(UUID.fromString(row.path("id").asString()), row.path("revision").asInt(), action,
                    OffsetDateTime.parse(row.path("answeredAt").asString()).toInstant(), row.path("conclusion").asString(),
                    row.path("relatedKeywords").valueStream().map(JsonNode::asString).toList(), a, b,
                    external.isObject() ? new RecommendationResponse.ExternalKnowledge(external.path("summary").asString(), external.path("sourceUrl").asString()) : null,
                    !ta.equals(tb)));
        }
        bridges.sort(Comparator.comparing(Bridge::answeredAt).reversed().thenComparing(bridge -> bridge.id().toString()));
        var nodes = hierarchy.roots.stream().map(topic -> {
            int[] c = tally.getOrDefault(topic.id().toString(), new int[3]);
            return new BridgeGraphResponse.Topic(topic.id(), topic.name(), hierarchy.subtreeNotes(topic.id()), c[0], c[1], c[2]);
        }).toList();
        int[] none = tally.getOrDefault(TopicGraphService.UNASSIGNED, new int[3]);
        return new BridgeGraphResponse(nodes, new Counts(list.unassignedNoteCount(), none[0], none[1], none[2]),
                List.copyOf(bridges.subList(0, Math.min(LIMIT, bridges.size()))), new Summary(understood, confused, known, evidenceLost));
    }

    /** slot 0은 crossCount, 1은 internalCount. 이해 안 됨이면 confusedCount(2)도 하나 올린다. */
    private static void count(Map<String, int[]> tally, String topic, int slot, boolean confused) {
        int[] c = tally.computeIfAbsent(topic, ignored -> new int[3]);
        c[slot]++;
        if (confused) c[2]++;
    }

    private static RecommendationResponse.Evidence evidence(JsonNode e) {
        return new RecommendationResponse.Evidence(UUID.fromString(e.path("noteId").asString()), e.path("noteTitle").asString(), e.path("noteVersion").asInt(),
                e.path("startOffset").asInt(), e.path("endOffset").asInt(), e.path("quote").asString());
    }

    /** 사이드바 주제 목록으로 만든 계층. 노트의 주제를 최상위 주제로 올리고 하위 주제까지의 노트 수를 더한다. */
    static final class Hierarchy {
        final List<TopicResponse> roots;
        private final Map<UUID, TopicResponse> byId = new HashMap<>();
        private final Map<UUID, UUID> rootOf = new HashMap<>();

        Hierarchy(List<TopicResponse> all) {
            all.forEach(topic -> byId.put(topic.id(), topic));
            this.roots = all.stream().filter(topic -> topic.parentId() == null).toList();
        }

        /** 주제의 최상위 주제 id. 계층이 끊겼거나(있을 수 없지만) 돌면 null이다. */
        UUID root(UUID id) {
            return rootOf.computeIfAbsent(id, key -> {
                Set<UUID> seen = new HashSet<>();
                for (TopicResponse at = byId.get(key); at != null && seen.add(at.id()); at = at.parentId() == null ? null : byId.get(at.parentId())) {
                    if (at.parentId() == null) return at.id();
                }
                return null;
            });
        }

        TopicRef top(JsonNode topicId) {
            if (!topicId.isString()) return UNASSIGNED;
            UUID root = root(UUID.fromString(topicId.asString()));
            return root == null ? UNASSIGNED : new TopicRef(root.toString(), byId.get(root).name());
        }

        long subtreeNotes(UUID top) {
            return byId.values().stream().filter(topic -> top.equals(root(topic.id()))).mapToLong(TopicResponse::noteCount).sum();
        }
    }
}
