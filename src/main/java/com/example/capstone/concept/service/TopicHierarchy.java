package com.example.capstone.concept.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import com.example.capstone.concept.dto.response.BridgeGraphResponse.TopicRef;
import com.example.capstone.topic.dto.response.TopicResponse;

/** 사이드바 주제 목록으로 만든 계층. 노트의 주제를 최상위 주제로 올리고 하위 주제까지의 노트 수를 더한다. */
public final class TopicHierarchy {
    public static final TopicRef UNASSIGNED = new TopicRef(TopicGraphService.UNASSIGNED, "미분류");
    final List<TopicResponse> roots;
    private final Map<UUID, TopicResponse> byId = new HashMap<>();
    private final Map<UUID, UUID> rootOf = new HashMap<>();

    public TopicHierarchy(List<TopicResponse> all) {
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

    /** 노트의 주제 id(JSON 문자열, 미분류면 null)를 최상위 주제로 올린다. 모르는 주제는 미분류로 본다. */
    public TopicRef top(JsonNode topicId) {
        if (!topicId.isString()) return UNASSIGNED;
        UUID root = root(UUID.fromString(topicId.asString()));
        return root == null ? UNASSIGNED : new TopicRef(root.toString(), byId.get(root).name());
    }

    long subtreeNotes(UUID top) {
        return byId.values().stream().filter(topic -> top.equals(root(topic.id()))).mapToLong(TopicResponse::noteCount).sum();
    }
}
