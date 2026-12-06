package com.example.capstone.topic;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.capstone.support.ApiIntegrationSupport;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 주제의 수강 학기(#210, docs #61): 받기, 검증, 옮길 때 비우기, 학기가 없는 주제의 응답은 전과 같음 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class TopicTermIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");

    private ResultActions create(String body) throws Exception { return call("POST","/api/topics",body); }
    private ResultActions patch(UUID id,String body) throws Exception { return call("PATCH","/api/topics/"+id,body); }
    private UUID id(ResultActions created) throws Exception { return UUID.fromString(json(created.andExpect(status().isCreated())).path("id").asString()); }
    private UUID root(String name,int year,String term) throws Exception {
        return id(create("{\"name\":\""+name+"\",\"termYear\":"+year+",\"term\":\""+term+"\"}"));
    }
    private UUID child(String name,UUID parent) throws Exception { return id(create("{\"name\":\""+name+"\",\"parentId\":\""+parent+"\"}")); }
    private JsonNode listed(UUID id) throws Exception {
        for(var topic:json(call("GET","/api/topics",null)).path("topics")) if(topic.path("id").asString().equals(id.toString())) return topic;
        throw new AssertionError("주제 없음 "+id);
    }
    private void rejected(ResultActions result,String field,String reason) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.details.fields.length()").value(1))
                .andExpect(jsonPath("$.error.details.fields[0].field").value(field))
                .andExpect(jsonPath("$.error.details.fields[0].reason").value(reason));
    }
    private void assertTerm(JsonNode topic,Integer year,String term) {
        if(year==null) {
            assertThat(topic.has("termYear")).as("termYear 필드").isFalse();
            assertThat(topic.has("term")).as("term 필드").isFalse();
        } else {
            assertThat(topic.path("termYear").asInt()).isEqualTo(year);
            assertThat(topic.path("term").asString()).isEqualTo(term);
        }
    }

    @Test
    void createAcceptsTermOnRootsAndEveryTermValue() throws Exception {
        int year=2000;
        for(String term:new String[]{"first","summer","second","winter"}) {
            JsonNode created=json(create("{\"name\":\"과목 "+term+"\",\"termYear\":"+(year++)+",\"term\":\""+term+"\"}").andExpect(status().isCreated()));
            assertTerm(created,year-1,term);
            assertTerm(listed(UUID.fromString(created.path("id").asString())),year-1,term);
        }
        assertTerm(json(create("{\"name\":\"끝 연도\",\"termYear\":2100,\"term\":\"winter\"}").andExpect(status().isCreated())),2100,"winter");
    }

    @Test
    void createWithoutTermOrWithBothNullIsTheSameAsBefore() throws Exception {
        assertTerm(json(create("{\"name\":\"이름만\"}").andExpect(status().isCreated())),null,null);
        assertTerm(json(create("{\"name\":\"둘 다 null\",\"termYear\":null,\"term\":null}").andExpect(status().isCreated())),null,null);
        UUID parent=root("부모",2026,"first");
        assertTerm(json(create("{\"name\":\"하위 null\",\"parentId\":\""+parent+"\",\"termYear\":null,\"term\":null}").andExpect(status().isCreated())),null,null);
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=? and term_year is null and term is null",Long.class,userId)).isEqualTo(3);
    }

    @Test
    void createValidatesTerm() throws Exception {
        rejected(create("{\"name\":\"A\",\"termYear\":2026}"),"term","invalid");
        rejected(create("{\"name\":\"A\",\"term\":\"first\"}"),"termYear","invalid");
        rejected(create("{\"name\":\"A\",\"termYear\":2026,\"term\":null}"),"term","invalid");
        rejected(create("{\"name\":\"A\",\"termYear\":null,\"term\":\"first\"}"),"termYear","invalid");
        rejected(create("{\"name\":\"A\",\"termYear\":1999,\"term\":\"first\"}"),"termYear","out_of_range");
        rejected(create("{\"name\":\"A\",\"termYear\":2101,\"term\":\"first\"}"),"termYear","out_of_range");
        for(String bad:new String[]{"\"spring\"","\"FIRST\"","\"\"","\"1\"","1"}) {
            rejected(create("{\"name\":\"A\",\"termYear\":2026,\"term\":"+bad+"}"),"term","invalid");
        }
        UUID parent=topic("부모");
        rejected(create("{\"name\":\"A\",\"parentId\":\""+parent+"\",\"termYear\":2026,\"term\":\"first\"}"),"termYear","not_root");
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=? and name='A'",Long.class,userId)).isZero();
    }

    @Test
    void termErrorsFollowTheContractOrderFormatRangeOwnershipRoot() throws Exception {
        UUID mine=topic("내 부모");
        UUID others=UUID.fromString(json(call("POST","/api/topics","{\"name\":\"남의 부모\"}",otherBearer).andExpect(status().isCreated())).path("id").asString());
        UUID missing=UUID.randomUUID();
        // 만들 때: 남의 주제나 없는 주제를 parentId로 주고 학기를 보내면 not_root가 아니라 404다
        for(UUID parent:new UUID[]{others,missing}) {
            create("{\"name\":\"A\",\"parentId\":\""+parent+"\",\"termYear\":2026,\"term\":\"first\"}").andExpect(status().isNotFound());
            // 형식과 범위는 소유보다 먼저다
            rejected(create("{\"name\":\"A\",\"parentId\":\""+parent+"\",\"termYear\":2026}"),"term","invalid");
            rejected(create("{\"name\":\"A\",\"parentId\":\""+parent+"\",\"termYear\":1999,\"term\":\"first\"}"),"termYear","out_of_range");
        }
        rejected(create("{\"name\":\"A\",\"parentId\":\""+mine+"\",\"termYear\":2026,\"term\":\"first\"}"),"termYear","not_root");
        // 형식(허용 밖 학기 값)은 범위보다 먼저다
        rejected(create("{\"name\":\"A\",\"termYear\":1999,\"term\":\"spring\"}"),"term","invalid");
        // 고칠 때: 형식 → 범위 → 주제 소유 → 최상위 여부
        UUID sub=child("하위",mine);
        rejected(patch(sub,"{\"termYear\":1999,\"term\":\"spring\"}"),"term","invalid");
        rejected(patch(sub,"{\"termYear\":1999,\"term\":\"first\"}"),"termYear","out_of_range");
        rejected(patch(missing,"{\"termYear\":1999,\"term\":\"first\"}"),"termYear","out_of_range");
        patch(missing,"{\"termYear\":2026,\"term\":\"first\"}").andExpect(status().isNotFound());
        call("PATCH","/api/topics/"+sub,"{\"termYear\":2026,\"term\":\"first\"}",otherBearer).andExpect(status().isNotFound());
        rejected(patch(sub,"{\"termYear\":2026,\"term\":\"first\"}"),"termYear","not_root");
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id in (?,?) and name='A'",Long.class,userId,otherId)).isZero();
    }

    @Test
    void patchSetsChangesAndClearsTerm() throws Exception {
        UUID a=topic("A");
        patch(a,"{\"termYear\":2025,\"term\":\"second\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.termYear").value(2025)).andExpect(jsonPath("$.term").value("second"))
                .andExpect(jsonPath("$.name").value("A")).andExpect(jsonPath("$.colorSlot").value(1));
        // 이름이나 색만 보내면 학기는 그대로다
        patch(a,"{\"name\":\"B\"}").andExpect(status().isOk()).andExpect(jsonPath("$.termYear").value(2025)).andExpect(jsonPath("$.term").value("second"));
        patch(a,"{\"colorSlot\":7}").andExpect(status().isOk()).andExpect(jsonPath("$.termYear").value(2025)).andExpect(jsonPath("$.term").value("second"));
        assertTerm(listed(a),2025,"second");
        // 이름과 학기를 함께 바꾼다
        patch(a,"{\"name\":\"C\",\"termYear\":2026,\"term\":\"winter\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("C")).andExpect(jsonPath("$.termYear").value(2026)).andExpect(jsonPath("$.term").value("winter"));
        // 둘 다 null이면 비우고 응답에서 두 필드가 빠진다
        assertTerm(json(patch(a,"{\"termYear\":null,\"term\":null}").andExpect(status().isOk())),null,null);
        assertTerm(listed(a),null,null);
        assertThat(jdbc.queryForObject("select count(*) from topic where id=? and term_year is null and term is null",Long.class,a)).isEqualTo(1);
        // 이미 비어 있어도 둘 다 null은 받는다
        patch(a,"{\"termYear\":null,\"term\":null}").andExpect(status().isOk());
    }

    @Test
    void patchValidatesTerm() throws Exception {
        UUID a=root("A",2026,"first");
        UUID sub=child("하위",a);
        rejected(patch(a,"{\"termYear\":2026}"),"term","invalid");
        rejected(patch(a,"{\"term\":\"first\"}"),"termYear","invalid");
        rejected(patch(a,"{\"termYear\":null}"),"term","invalid");
        rejected(patch(a,"{\"term\":null}"),"termYear","invalid");
        rejected(patch(a,"{\"termYear\":2026,\"term\":null}"),"term","invalid");
        rejected(patch(a,"{\"termYear\":null,\"term\":\"second\"}"),"termYear","invalid");
        rejected(patch(a,"{\"name\":\"X\",\"termYear\":2026}"),"term","invalid");
        rejected(patch(a,"{\"termYear\":1999,\"term\":\"first\"}"),"termYear","out_of_range");
        rejected(patch(a,"{\"termYear\":2101,\"term\":\"first\"}"),"termYear","out_of_range");
        rejected(patch(a,"{\"termYear\":2026,\"term\":\"autumn\"}"),"term","invalid");
        rejected(patch(sub,"{\"termYear\":2026,\"term\":\"first\"}"),"termYear","not_root");
        // 하위 주제에 둘 다 null은 받고 바꾸는 것이 없다. 부분 요청이나 잘못된 값은 하위 주제라도 입력 오류다
        patch(sub,"{\"termYear\":null,\"term\":null}").andExpect(status().isOk()).andExpect(jsonPath("$.name").value("하위"));
        rejected(patch(sub,"{\"termYear\":null}"),"term","invalid");
        rejected(patch(sub,"{\"termYear\":3000,\"term\":\"first\"}"),"termYear","out_of_range");
        // 입력 오류는 아무것도 바꾸지 않는다
        patch(a,"{\"name\":\"Y\",\"termYear\":2030}");
        assertThat(listed(a).path("name").asString()).isEqualTo("A");
        assertTerm(listed(a),2026,"first");
        assertTerm(listed(sub),null,null);
        patch(a,"{}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.details.fields[0].reason").value("empty"));
        patch(UUID.randomUUID(),"{\"termYear\":2026,\"term\":\"first\"}").andExpect(status().isNotFound());
        patch(a,"{\"termYear\":2026,\"term\":\"first\"}").andExpect(status().isOk());
        call("PATCH","/api/topics/"+a,"{\"termYear\":2020,\"term\":\"first\"}",otherBearer).andExpect(status().isNotFound());
        assertTerm(listed(a),2026,"first");
    }

    /** JSON 타입이 틀린 학기 값과 그 오류(field, reason). 만들기와 고치기가 같다. int에 들지 않는 정수는 범위 밖이다 */
    private static final String[][] WRONG_TYPES={
        {"\"termYear\":\"2026\",\"term\":\"first\"","termYear","invalid"},
        {"\"termYear\":2026.5,\"term\":\"first\"","termYear","invalid"},
        {"\"termYear\":2026.0,\"term\":\"first\"","termYear","invalid"},
        {"\"termYear\":true,\"term\":\"first\"","termYear","invalid"},
        {"\"termYear\":99999999999,\"term\":\"first\"","termYear","out_of_range"},
        {"\"termYear\":-99999999999,\"term\":\"first\"","termYear","out_of_range"},
        {"\"termYear\":2026,\"term\":5","term","invalid"},
    };

    @Test
    void patchRejectsWrongJsonTypesOfTerm() throws Exception {
        UUID a=root("A",2026,"first");
        for(String[] wrong:WRONG_TYPES) rejected(patch(a,"{"+wrong[0]+"}"),wrong[1],wrong[2]);
        assertTerm(listed(a),2026,"first");
    }

    @Test
    void createRejectsWrongJsonTypesOfTermLikePatch() throws Exception {
        for(String[] wrong:WRONG_TYPES) rejected(create("{\"name\":\"A\","+wrong[0]+"}"),wrong[1],wrong[2]);
        // 하위 주제여도 형식이 최상위 여부보다 먼저다(고치기와 같다)
        UUID parent=topic("부모");
        rejected(create("{\"name\":\"A\",\"parentId\":\""+parent+"\",\"termYear\":\"2026\",\"term\":\"first\"}"),"termYear","invalid");
        assertThat(jdbc.queryForObject("select count(*) from topic where user_id=? and name='A'",Long.class,userId)).isZero();
    }

    @Test
    void createKeepsNameAndParentIdBehaviorWithTermTypeCheck() throws Exception {
        // 이름 오류는 학기 오류(타입이 틀린 학기 값 포함)보다 먼저다
        rejected(create("{}"),"name","empty");
        rejected(create("{\"name\":null}"),"name","empty");
        rejected(create("{\"name\":\"\"}"),"name","empty");
        rejected(create("{\"termYear\":2026,\"term\":\"first\"}"),"name","empty");
        rejected(create("{\"name\":\"\",\"termYear\":\"2026\",\"term\":\"first\"}"),"name","empty");
        rejected(create("{\"name\":\"a/b\",\"termYear\":1999,\"term\":\"first\"}"),"name","contains_slash");
        // 읽을 수 없는 name·parentId는 전과 같이 필드 없는 400이다
        for(String body:new String[]{"{\"name\":[\"x\"]}","{\"name\":\"A\",\"parentId\":\"not-a-uuid\"}","{\"name\":\"A\",\"parentId\":5}"}) {
            create(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.message").value("요청 값이 올바르지 않습니다.")).andExpect(jsonPath("$.error.details").doesNotExist());
        }
        create("{\"name\":\"A\",\"parentId\":\""+UUID.randomUUID()+"\"}").andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        UUID parent=root("부모",2026,"first");
        create("{\"name\":\" 부모 \",\"termYear\":2025,\"term\":\"second\"}").andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("TOPIC_NAME_TAKEN"));
        create("{\"name\":\"하위\",\"parentId\":\""+parent+"\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("하위")).andExpect(jsonPath("$.parentId").value(parent.toString()));
        create("{\"name\":\"A\",\"parentId\":null,\"termYear\":2026,\"term\":\"first\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.parentId").isEmpty()).andExpect(jsonPath("$.termYear").value(2026));
    }

    @Test
    void termOnlyBodyCountsAsSomethingToChange() throws Exception {
        UUID a=root("A",2026,"first");
        // 하나 이상 보내야 한다는 검사에 학기도 든다. 둘 다 null만 보내도 빈 요청이 아니다
        patch(a,"{\"termYear\":null,\"term\":null}").andExpect(status().isOk());
        patch(a,"{}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.details.fields[0].field").value("body"))
                .andExpect(jsonPath("$.error.details.fields[0].reason").value("empty"));
        patch(a,"{\"name\":null,\"colorSlot\":null}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.details.fields[0].reason").value("empty"));
    }

    @Test
    void movingRootUnderAnotherTopicClearsTermAndMovingBackDoesNotRestoreIt() throws Exception {
        UUID a=root("A",2026,"first");
        UUID b=root("B",2025,"second");
        UUID plain=topic("C");
        assertTerm(json(call("PUT","/api/topics/"+a+"/parent","{\"parentId\":\""+b+"\"}").andExpect(status().isOk())),null,null);
        assertTerm(listed(a),null,null);
        assertTerm(listed(b),2025,"second");
        assertThat(jdbc.queryForObject("select count(*) from topic where id=? and term_year is null and term is null",Long.class,a)).isEqualTo(1);
        assertTerm(json(call("PUT","/api/topics/"+a+"/parent","{\"parentId\":null}").andExpect(status().isOk())),null,null);
        assertTerm(listed(a),null,null);
        // 학기가 없는 최상위 주제를 옮겨도 달라지는 것이 없다
        assertTerm(json(call("PUT","/api/topics/"+plain+"/parent","{\"parentId\":\""+b+"\"}").andExpect(status().isOk())),null,null);
        // 같은 부모로 보내면 아무것도 바꾸지 않는다
        assertTerm(json(call("PUT","/api/topics/"+b+"/parent","{\"parentId\":null}").andExpect(status().isOk())),2025,"second");
        // 다시 최상위가 된 주제는 값이 없고, 사용자가 적을 수 있다
        patch(a,"{\"termYear\":2027,\"term\":\"summer\"}").andExpect(status().isOk());
    }

    @Test
    void deletingTopicLeavesTermOfOthersAndPromotedChildrenHaveNone() throws Exception {
        UUID a=root("A",2026,"first");
        UUID sub=child("하위",a);
        UUID keep=root("남는 주제",2024,"winter");
        call("DELETE","/api/topics/"+a,null).andExpect(status().isNoContent());
        assertTerm(listed(sub),null,null);
        assertTerm(listed(keep),2024,"winter");
    }

    @Test
    void topicListAndOrderResponsesCarryTermOnlyWhereWritten() throws Exception {
        UUID withTerm=root("학기 있음",2026,"second");
        UUID plain=topic("학기 없음");
        JsonNode ordered=json(call("PUT","/api/topics/order","{\"topicIds\":[\""+plain+"\",\""+withTerm+"\"]}").andExpect(status().isOk()));
        assertTerm(ordered.path("topics").get(0),null,null);
        assertTerm(ordered.path("topics").get(1),2026,"second");
        JsonNode conflict=json(call("PUT","/api/topics/order","{\"topicIds\":[\""+plain+"\"]}").andExpect(status().isConflict()));
        assertTerm(conflict.path("error").path("details").path("current").path("topics").get(1),2026,"second");
        assertTerm(conflict.path("error").path("details").path("current").path("topics").get(0),null,null);
    }

    @Test
    void responsesForTopicsWithoutTermAreCharacterForCharacterTheSameAsBefore() throws Exception {
        String createdBody=create("{\"name\":\"가과목\"}").andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        JsonNode created=mapper.readTree(createdBody);
        UUID rootId=UUID.fromString(created.path("id").asString());
        String createdAt=created.path("createdAt").asString();
        String before="{\"id\":\""+rootId+"\",\"parentId\":null,\"name\":\"가과목\",\"sortOrder\":0,\"noteCount\":0,\"colorSlot\":1,\"createdAt\":\""+createdAt+"\"}";
        assertThat(createdBody).isEqualTo(before);

        String childBody=create("{\"name\":\"하위\",\"parentId\":\""+rootId+"\"}").andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        JsonNode child=mapper.readTree(childBody);
        String childBefore="{\"id\":\""+child.path("id").asString()+"\",\"parentId\":\""+rootId+"\",\"name\":\"하위\",\"sortOrder\":0,\"noteCount\":0,\"colorSlot\":null,\"createdAt\":\""+child.path("createdAt").asString()+"\"}";
        assertThat(childBody).isEqualTo(childBefore);

        String listBody=call("GET","/api/topics",null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        // 목록의 순서는 이 변경과 무관하므로(sortOrder, 이름 순) 주제마다 글자를 견준다
        JsonNode listed=mapper.readTree(listBody);
        assertThat(new java.util.ArrayList<>(listed.propertyNames())).containsExactly("topics","unassignedNoteCount");
        // 만들기 응답의 createdAt 은 메모리의 시각이고 그 뒤의 응답은 DB 에서 읽은 시각이라 자릿수가 다를 수 있다(리눅스는 나노초, DB 는 마이크로초). 시각은 목록이 준 값으로 견준다
        java.util.Map<String,String> stored=new java.util.HashMap<>();
        for(JsonNode topic:listed.path("topics")) stored.put(topic.path("id").asString(),topic.path("createdAt").asString());
        before=before.replace("\"createdAt\":\""+createdAt+"\"","\"createdAt\":\""+stored.get(rootId.toString())+"\"");
        childBefore=childBefore.replace("\"createdAt\":\""+child.path("createdAt").asString()+"\"","\"createdAt\":\""+stored.get(child.path("id").asString())+"\"");
        assertThat(java.util.stream.StreamSupport.stream(listed.path("topics").spliterator(),false).map(JsonNode::toString).toList()).containsExactlyInAnyOrder(before,childBefore);

        // 이름이나 색만 고치는 요청, 옮기는 요청의 응답도 같다
        String patched=patch(rootId,"{\"colorSlot\":3}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(patched).isEqualTo(before.replace("\"colorSlot\":1","\"colorSlot\":3"));
        String renamed=patch(rootId,"{\"name\":\"새 이름\"}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(renamed).isEqualTo(before.replace("\"colorSlot\":1","\"colorSlot\":3").replace("가과목","새 이름"));
        String moved=call("PUT","/api/topics/"+rootId+"/parent","{\"parentId\":null}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(moved).isEqualTo(renamed);
    }

    @Test
    void termFieldsFollowTheColorFieldInTheJsonWhenPresent() throws Exception {
        String body=create("{\"name\":\"운영체제\",\"termYear\":2026,\"term\":\"first\"}").andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        JsonNode topic=mapper.readTree(body);
        assertThat(body).isEqualTo("{\"id\":\""+topic.path("id").asString()+"\",\"parentId\":null,\"name\":\"운영체제\",\"sortOrder\":0,\"noteCount\":0,\"colorSlot\":1,"
                +"\"termYear\":2026,\"term\":\"first\",\"createdAt\":\""+topic.path("createdAt").asString()+"\"}");
    }

    @Test
    void databaseRejectsInconsistentTerm() throws Exception {
        UUID a=root("A",2026,"first");
        UUID sub=child("하위",a);
        assertThatThrownBy(() -> jdbc.update("update topic set term_year = 1999 where id = ?",a)).isNotNull();
        assertThatThrownBy(() -> jdbc.update("update topic set term_year = 2101 where id = ?",a)).isNotNull();
        assertThatThrownBy(() -> jdbc.update("update topic set term = 'spring' where id = ?",a)).isNotNull();
        assertThatThrownBy(() -> jdbc.update("update topic set term = null where id = ?",a)).isNotNull();
        assertThatThrownBy(() -> jdbc.update("update topic set term_year = null where id = ?",a)).isNotNull();
        assertThatThrownBy(() -> jdbc.update("update topic set term_year = 2026, term = 'first' where id = ?",sub)).isNotNull();
        UUID b=topic("B");
        assertThatThrownBy(() -> jdbc.update("update topic set parent_id = ? where id = ?",b,a)).isNotNull();
        assertTerm(listed(a),2026,"first");
    }
}
