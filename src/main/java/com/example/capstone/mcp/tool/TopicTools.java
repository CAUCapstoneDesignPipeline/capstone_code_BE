package com.example.capstone.mcp.tool;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;

import com.example.capstone.topic.service.TopicService;

@Component
@ConditionalOnBooleanProperty("capstone.mcp.enabled")
public class TopicTools {

    private static final String LIST_TOPICS_OUTPUT = """
            {"type":"object","properties":{
              "topics":{"type":"array","items":{"type":"object","properties":{
                "id":{"type":"string","format":"uuid"},
                "parentId":{"type":["string","null"],"format":"uuid"},
                "name":{"type":"string"},
                "sortOrder":{"type":"integer"},
                "noteCount":{"type":"integer"},
                "colorSlot":{"type":["integer","null"],"minimum":1,"maximum":24},
                "termYear":{"type":"integer","minimum":2000,"maximum":2100},
                "term":{"type":"string","enum":["first","summer","second","winter"]},
                "createdAt":{"type":"string","format":"date-time"}},
                "required":["id","parentId","name","sortOrder","noteCount","createdAt"]}},
              "unassignedNoteCount":{"type":"integer"}},
             "required":["topics","unassignedNoteCount"]}
            """;

    private final TopicService topics;
    private final McpToolSupport support;

    public TopicTools(TopicService topics, McpToolSupport support) {
        this.topics = topics;
        this.support = support;
    }

    public SyncToolSpecification listTopics() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("list_topics")
                .description("사용자의 주제(노트 폴더) 목록과 주제별 노트 수, 미분류 노트 수를 돌려준다. "
                        + "주제는 하위 주제를 가질 수 있고 parentId가 부모 주제다(최상위는 null). "
                        + "noteCount는 그 주제에 바로 속한 노트 수다. 주제 이름으로 topicId를 찾을 때 먼저 부른다.")
                .inputSchema(support.schema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"))
                .outputSchema(support.schema(LIST_TOPICS_OUTPUT))
                .annotations(McpToolSupport.hints(true, false, true))
                .build();
        return support.tool(tool, call -> topics.list(call.userId()));
    }
}
