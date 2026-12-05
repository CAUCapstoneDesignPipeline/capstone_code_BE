package com.example.capstone.topic;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.topic.service.TopicService;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 주제 색 칸 번호(#204): 최상위가 될 때 빈 칸 배정, 하위로 가면 비움, PATCH로 직접 바꾸기 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class TopicColorSlotIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    @Autowired private TopicService service;

    private UUID child(String name,UUID parent) throws Exception {
        return UUID.fromString(json(call("POST","/api/topics","{\"name\":\""+name+"\",\"parentId\":\""+parent+"\"}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.colorSlot").isEmpty())).path("id").asString());
    }
    private Integer slot(UUID id) throws Exception {
        for(var topic:json(call("GET","/api/topics",null)).path("topics")) {
            if(topic.path("id").asString().equals(id.toString())) return topic.path("colorSlot").isNull()?null:topic.path("colorSlot").asInt();
        }
        throw new AssertionError("주제 없음 "+id);
    }
    private void move(UUID id,UUID parent) throws Exception {
        call("PUT","/api/topics/"+id+"/parent",parent==null?"{\"parentId\":null}":"{\"parentId\":\""+parent+"\"}").andExpect(status().isOk());
    }

    @Test
    void rootsTakeTheSmallestFreeSlotAndChildrenHaveNone() throws Exception {
        UUID a=topic("A"); UUID b=topic("B"); UUID c=topic("C");
        assertThat(java.util.List.of(slot(a),slot(b),slot(c))).containsExactly(1,2,3);
        UUID sub=child("하위",a);
        assertThat(slot(sub)).isNull();
        // 지운 주제의 칸은 다음 주제가 쓴다
        call("DELETE","/api/topics/"+b,null).andExpect(status().isNoContent());
        assertThat(slot(topic("D"))).isEqualTo(2);
        // MCP 도구도 같은 서비스 경로로 만든다
        assertThat(service.create(userId,"MCP 주제",null).colorSlot()).isEqualTo(4);
        assertThat(service.create(userId,"MCP 하위",a).colorSlot()).isNull();
        // 다른 사용자의 칸과는 섞이지 않는다
        call("POST","/api/topics","{\"name\":\"타인\"}",otherBearer).andExpect(jsonPath("$.colorSlot").value(1));
    }

    @Test
    void movingAndDeletingFollowTheRootRule() throws Exception {
        UUID a=topic("A"); UUID b=topic("B"); UUID c=topic("C");
        // 하위로 옮기면 칸을 비우고, 그 칸은 빈 칸이 된다
        move(b,a);
        assertThat(slot(b)).isNull();
        assertThat(slot(topic("D"))).isEqualTo(2);
        // 다시 최상위로 오면 그때 빈 칸을 받는다
        move(b,null);
        assertThat(slot(b)).isEqualTo(4);
        // 최상위 주제를 지우면 올라온 하위 주제가 차례로 빈 칸을 받는다 (지운 주제의 칸 포함)
        UUID x=child("X",c); UUID y=child("Y",c);
        call("DELETE","/api/topics/"+c,null).andExpect(status().isNoContent());
        assertThat(java.util.List.of(slot(x),slot(y))).containsExactlyInAnyOrder(3,5);
    }

    @Test
    void allSlotsTakenLeavesNullAndUsersMayPickAnySlot() throws Exception {
        UUID first=topic("주제 1");
        for(int i=2;i<=24;i++) topic("주제 "+i);
        UUID extra=topic("주제 25");
        assertThat(slot(extra)).isNull();
        // 다른 주제가 쓰는 칸도 고를 수 있고 그 주제는 바뀌지 않는다
        call("PATCH","/api/topics/"+extra,"{\"colorSlot\":1}").andExpect(status().isOk())
                .andExpect(jsonPath("$.colorSlot").value(1)).andExpect(jsonPath("$.name").value("주제 25"));
        assertThat(slot(first)).isEqualTo(1);
        // 같은 칸을 둘이 쓰면 하나를 지워도 그 칸은 아직 쓰는 중이다
        call("DELETE","/api/topics/"+first,null).andExpect(status().isNoContent());
        assertThat(slot(topic("주제 26"))).isNull();
    }

    @Test
    void patchValidatesColorAndKeepsUntouchedFields() throws Exception {
        UUID a=topic("A");
        UUID sub=child("하위",a);
        call("PATCH","/api/topics/"+a,"{\"name\":\"새 이름\"}").andExpect(status().isOk()).andExpect(jsonPath("$.colorSlot").value(1));
        call("PATCH","/api/topics/"+a,"{\"colorSlot\":24}").andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("새 이름")).andExpect(jsonPath("$.colorSlot").value(24));
        for(String bad:new String[]{"0","25"}) {
            call("PATCH","/api/topics/"+a,"{\"colorSlot\":"+bad+"}").andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.details.fields[0].reason").value("out_of_range"));
        }
        call("PATCH","/api/topics/"+sub,"{\"colorSlot\":3}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.details.fields[0].field").value("colorSlot"))
                .andExpect(jsonPath("$.error.details.fields[0].reason").value("not_root"));
        call("PATCH","/api/topics/"+a,"{}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.details.fields[0].reason").value("empty"));
        call("PATCH","/api/topics/"+a,"{\"colorSlot\":5}",otherBearer).andExpect(status().isNotFound());
        assertThat(slot(a)).isEqualTo(24);
        // DB도 범위와 최상위 규칙을 막는다
        assertThatThrownBy(() -> jdbc.update("update topic set color_slot = 3 where id = ?",sub)).isNotNull();
        assertThatThrownBy(() -> jdbc.update("update topic set color_slot = 30 where id = ?",a)).isNotNull();
    }
}
