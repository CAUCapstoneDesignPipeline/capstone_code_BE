package com.example.capstone.concept;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 전체 그래프 v2 연결 조회(설계서 6장). 실제 분석 저장 경로로 결과·피드백을 만들고 GET /graph/bridges와 저장소 행을 확인한다. */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.worker-enabled=false","capstone.ai.execution.poll-ms=3600000"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class BridgeGraphIntegrationTest extends ApiIntegrationSupport {
    static final java.nio.file.Path policy=policy();
    static java.nio.file.Path policy() { try { var p=java.nio.file.Files.createTempFile("bridge-graph-policy-",".json");java.nio.file.Files.writeString(p,com.example.capstone.analysis.support.SyntheticPipelineServer.POLICY);return p; } catch(Exception e) { throw new IllegalStateException(e); } }
    @org.springframework.test.context.DynamicPropertySource static void config(org.springframework.test.context.DynamicPropertyRegistry p) { p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @org.junit.jupiter.api.AfterAll static void cleanupPolicy() throws Exception { java.nio.file.Files.delete(policy); }
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    @Autowired AnalysisWorkService work;
    @Autowired RecommendationRepository recommendations;

    /** 추천 하나: 경로 개념 이름과 근거 노트(첫 노트가 요청 노트일 필요는 없다). */
    record Rec(String label,List<UUID> notes) { }

    @BeforeEach void enable() { jdbc.update("update feature_flag set enabled=true where key='graph_v2'"); }

    @Test void answersSplitIntoBridgesAndSummaryAndTopicsRollUp() throws Exception {
        UUID os=topic("운영체제"),db=topic("데이터베이스"),memory=child("메모리",os);
        UUID paging=note("페이징",memory,"페이지 테이블은 가상 주소를 물리 주소로 바꾼다.");
        UUID buffer=note("버퍼 풀",db,"버퍼 풀은 디스크 페이지를 메모리에 둔다.");
        UUID wal=note("WAL",db,"로그를 먼저 쓰고 데이터를 나중에 쓴다.");
        UUID memo=note("메모",null,"주제 없이 적은 메모다.");
        UUID sched=note("스케줄링",os,"스케줄러는 다음에 실행할 프로세스를 고른다.");
        UUID index=note("인덱스",db,"B+트리 인덱스는 범위 검색이 빠르다.");
        UUID cache=note("캐시",os,"캐시는 가까운 곳에 사본을 둔다.");

        Map<String,String> ids=analyze(userId,paging,List.of(new Rec("이해",List.of(paging,buffer)),new Rec("미분류로",List.of(paging,memo))));
        ids.putAll(analyze(userId,buffer,List.of(new Rec("주제안",List.of(buffer,wal)))));
        ids.putAll(analyze(userId,sched,List.of(new Rec("알던것",List.of(sched,buffer)),new Rec("답없음",List.of(sched,wal)))));
        ids.putAll(analyze(userId,index,List.of(new Rec("근거잃음",List.of(index,cache)))));

        feedback(ids.get("이해"),"understood");
        feedback(ids.get("주제안"),"confused");
        feedback(ids.get("미분류로"),"confused");
        feedback(ids.get("알던것"),"known");
        feedback(ids.get("근거잃음"),"confused");
        feedback(ids.get("미분류로"),"understood");
        call("PUT","/api/notes/"+index,"{\"title\":\"인덱스\",\"body\":\"근거 문장을 모두 지운 본문이다.\",\"version\":0}").andExpect(status().isOk());
        assertEquals("evidence_lost",jdbc.queryForObject("select freshness from analysis_result where claim_id=?",String.class,UUID.fromString(ids.get("근거잃음"))));

        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")));
        assertEquals(List.of("topics","unassigned","bridges","pending","pendingNotes","summary"),fields(graph));

        // 최상위 주제만, 사이드바 순서. 하위 주제의 노트도 최상위 주제의 수에 들어간다. 알고 있던 내용과 근거를 잃은 연결도 센다.
        JsonNode topics=graph.path("topics");
        assertEquals(2,topics.size());
        assertTopic(topics.get(0),os,"운영체제",3,4,0,1);
        assertTopic(topics.get(1),db,"데이터베이스",3,3,1,2);
        assertEquals(List.of("id","name","noteCount","crossCount","internalCount","confusedCount"),fields(topics.get(0)));
        JsonNode none=graph.path("unassigned");
        assertEquals(1,none.path("noteCount").asInt());assertEquals(1,none.path("crossCount").asInt());
        assertEquals(0,none.path("internalCount").asInt());assertEquals(0,none.path("confusedCount").asInt());

        JsonNode summary=graph.path("summary");
        assertEquals(List.of("understood","confused","known","evidenceLost","pending"),fields(summary));
        assertEquals(2,summary.path("understood").asInt());assertEquals(2,summary.path("confused").asInt());
        assertEquals(1,summary.path("known").asInt());assertEquals(1,summary.path("evidenceLost").asInt());assertEquals(1,summary.path("pending").asInt());

        // 답 대기(답없음: 스케줄링-WAL)는 결론 없이 주제 쌍과 수만 온다.
        JsonNode pending=graph.path("pending");
        assertEquals(1,pending.size());
        assertEquals(List.of("a","b","count","crossTopic"),fields(pending.get(0)));
        assertEquals(java.util.Set.of(os.toString(),db.toString()),java.util.Set.of(pending.get(0).path("a").path("id").asString(),pending.get(0).path("b").path("id").asString()));
        assertEquals(1,pending.get(0).path("count").asInt());assertTrue(pending.get(0).path("crossTopic").asBoolean());
        assertFalse(graph.toString().contains("결론-답없음"));
        // 노트 쌍별로도 온다 (스케줄링-WAL). 결론은 싣지 않는다
        JsonNode notes=graph.path("pendingNotes");
        assertEquals(1,notes.size());assertEquals(1,notes.get(0).path("count").asInt());
        assertEquals(java.util.Set.of(sched.toString(),wal.toString()),java.util.Set.of(notes.get(0).path("a").path("noteId").asString(),notes.get(0).path("b").path("noteId").asString()));
        assertEquals(List.of("noteId","noteTitle","topic"),fields(notes.get(0).path("a")));

        // 마지막에 답한 순서: 미분류로(이해함으로 바뀜) → 근거잃음 → 알던것 → 주제안 → 이해.
        JsonNode bridges=graph.path("bridges");
        assertEquals(List.of(ids.get("미분류로"),ids.get("근거잃음"),ids.get("알던것"),ids.get("주제안"),ids.get("이해")),ids(bridges));

        JsonNode late=bridges.get(0);
        assertEquals(List.of("id","revision","status","answeredAt","conclusion","relatedKeywords","a","b","externalKnowledge","crossTopic","evidenceLost"),fields(late));
        assertEquals("understood",late.path("status").asString());
        assertEquals(answeredAt(ids.get("미분류로"),"understood"),java.time.Instant.parse(late.path("answeredAt").asString()));
        assertEquals("결론-미분류로",late.path("conclusion").asString());
        assertEquals(List.of("미분류로"),late.path("relatedKeywords").valueStream().map(JsonNode::asString).toList());
        assertSide(late.path("a"),os.toString(),"운영체제",paging,"페이징");
        assertSide(late.path("b"),"none","미분류",memo,"메모");
        assertTrue(late.has("externalKnowledge") && late.path("externalKnowledge").isNull());
        assertTrue(late.path("crossTopic").asBoolean());assertFalse(late.path("evidenceLost").asBoolean());

        JsonNode lost=bridges.get(1);
        assertEquals("confused",lost.path("status").asString());assertTrue(lost.path("evidenceLost").asBoolean());
        assertSide(lost.path("a"),db.toString(),"데이터베이스",index,"인덱스");

        JsonNode known=bridges.get(2);
        assertEquals("known",known.path("status").asString());
        assertEquals(answeredAt(ids.get("알던것"),"known"),java.time.Instant.parse(known.path("answeredAt").asString()));
        assertSide(known.path("a"),os.toString(),"운영체제",sched,"스케줄링");

        JsonNode inside=bridges.get(3);
        assertEquals("confused",inside.path("status").asString());
        assertEquals(answeredAt(ids.get("주제안"),"confused"),java.time.Instant.parse(inside.path("answeredAt").asString()));
        assertSide(inside.path("a"),db.toString(),"데이터베이스",buffer,"버퍼 풀");
        assertSide(inside.path("b"),db.toString(),"데이터베이스",wal,"WAL");
        assertFalse(inside.path("crossTopic").asBoolean());

        JsonNode first=bridges.get(4);
        assertEquals(1,first.path("revision").asInt());
        assertSide(first.path("a"),os.toString(),"운영체제",paging,"페이징");
        assertSide(first.path("b"),db.toString(),"데이터베이스",buffer,"버퍼 풀");
        JsonNode evidence=first.path("a").path("evidence");
        assertEquals(List.of("noteId","noteTitle","noteVersion","startOffset","endOffset","quote"),fields(evidence));
        assertEquals(0,evidence.path("startOffset").asInt());assertEquals("페이지 테이블은 가상 주소를 물리 주소로 바꾼다.",evidence.path("quote").asString());

        // 노트를 옮기면 연결도 지금 주제를 따라간다.
        call("PUT","/api/notes/"+memo+"/topic","{\"topicId\":\""+db+"\"}").andExpect(status().isOk());
        JsonNode moved=json(call("GET","/api/graph/bridges",null)).path("bridges").get(0);
        assertSide(moved.path("b"),db.toString(),"데이터베이스",memo,"메모");

        // 지운 근거 문장을 되돌리면 근거 소실이 풀린다(저장된 freshness는 evidence_lost 그대로다).
        call("PUT","/api/notes/"+index,"{\"title\":\"인덱스\",\"body\":\"B+트리 인덱스는 범위 검색이 빠르다.\",\"version\":1}").andExpect(status().isOk());
        graph=json(call("GET","/api/graph/bridges",null));
        assertFalse(graph.path("bridges").get(1).path("evidenceLost").asBoolean());assertEquals(0,graph.path("summary").path("evidenceLost").asInt());

    }

    @Test void stalePathIsKeptAndReanalysisCountsOneRecommendation() throws Exception {
        UUID os=topic("운영체제"),db=topic("데이터베이스");
        UUID a=note("가",os,"가 노트의 근거 문장이다."),b=note("나",db,"나 노트의 근거 문장이다.");
        String id=analyze(userId,a,List.of(new Rec("경로",List.of(a,b)))).get("경로");
        feedback(id,"understood");
        // 같은 노트 쌍과 경로를 다시 분석하면 지문(추천 id)이 같아 결과가 둘이어도 연결은 하나다. 이번에는 나 노트에서 요청한다.
        String again=analyze(userId,b,List.of(new Rec("경로",List.of(a,b)))).get("경로");
        assertEquals(id,again);
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_result where claim_id=?",Integer.class,UUID.fromString(id)));
        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()));
        assertEquals(1,graph.path("bridges").size());assertEquals(1,graph.path("summary").path("understood").asInt());
        JsonNode bridge=graph.path("bridges").get(0);
        // a는 가장 새 결과를 낸 작업이 요청한 노트(나)다.
        assertSide(bridge.path("a"),db.toString(),"데이터베이스",b,"나");
        assertSide(bridge.path("b"),os.toString(),"운영체제",a,"가");
        assertEquals(1,graph.path("topics").get(0).path("crossCount").asInt());assertEquals(1,graph.path("topics").get(1).path("crossCount").asInt());

        // 같은 요청 노트(나)를 다시 분석하면 이전 작업의 결과는 stale이 된다. 문장은 노트에 남아 있으므로 그대로 그린다.
        analyze(userId,b,List.of(new Rec("다른경로",List.of(a,b))));
        String freshness=jdbc.queryForObject("select freshness from analysis_result where claim_id=? order by created_at desc,id desc limit 1",String.class,UUID.fromString(id));
        assertEquals("stale",freshness);
        graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(List.of(id),ids(graph.path("bridges")));assertEquals(0,graph.path("summary").path("evidenceLost").asInt());
    }

    @Test void premisesWithoutTheRequestedNoteStillDrawAndCountPending() throws Exception {
        // 도출은 작업의 모든 문서를 받으므로, 가를 분석해도 전제가 나·다에서만 나온 결과가 생긴다(#198).
        UUID os=topic("운영체제"),db=topic("데이터베이스");
        UUID requested=note("가",os,"요청한 노트의 문장이다."),b=note("나",os,"나 노트의 근거 문장이다."),c=note("다",db,"다 노트의 근거 문장이다.");
        Map<String,String> ids=analyze(userId,requested,List.of(new Rec("답함",List.of(b,c)),new Rec("대기",List.of(c,b))));
        JsonNode graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(2,graph.path("summary").path("pending").asInt());
        feedback(ids.get("답함"),"understood");
        graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(List.of(ids.get("답함")),ids(graph.path("bridges")));
        JsonNode bridge=graph.path("bridges").get(0);
        assertEquals(java.util.Set.of(b.toString(),c.toString()),java.util.Set.of(bridge.path("a").path("evidence").path("noteId").asString(),bridge.path("b").path("evidence").path("noteId").asString()));
        assertTrue(bridge.path("crossTopic").asBoolean());
        assertEquals(1,graph.path("summary").path("pending").asInt());
        assertEquals(1,graph.path("pending").get(0).path("count").asInt());
    }

    @Test void otherUsersResultsAndAnswersStayApart() throws Exception {
        UUID mineA=note("내 가",null,"내 가 노트의 근거 문장이다."),mineB=note("내 나",null,"내 나 노트의 근거 문장이다.");
        String mine=analyze(userId,mineA,List.of(new Rec("공유경로",List.of(mineA,mineB)))).get("공유경로");
        UUID theirTopic=UUID.fromString(json(call("POST","/api/topics","{\"name\":\"남의 주제\"}",otherBearer).andExpect(status().isCreated())).path("id").asString());
        UUID theirA=otherNote("남 가",theirTopic,"남 가 노트의 근거 문장이다."),theirB=otherNote("남 나",null,"남 나 노트의 근거 문장이다.");
        String theirs=analyze(otherId,theirA,List.of(new Rec("공유경로",List.of(theirA,theirB)),new Rec("남만",List.of(theirA,theirB)))).get("공유경로");
        assertNotEquals(mine,theirs);
        call("POST","/api/recommendations/"+theirs+"/feedback","{\"action\":\"understood\"}",otherBearer).andExpect(status().isNoContent());

        assertTrue(recommendations.bridges(userId).isEmpty());
        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()));
        assertEquals(0,graph.path("topics").size());assertEquals(0,graph.path("bridges").size());
        assertEquals(2,graph.path("unassigned").path("noteCount").asInt());
        assertEquals(0,graph.path("summary").path("understood").asInt());

        feedback(mine,"confused");
        graph=json(call("GET","/api/graph/bridges",null));
        assertEquals(List.of(mine),ids(graph.path("bridges")));
        assertEquals(1,graph.path("unassigned").path("internalCount").asInt());assertEquals(1,graph.path("unassigned").path("confusedCount").asInt());

        JsonNode their=json(call("GET","/api/graph/bridges",null,otherBearer));
        assertEquals(List.of(theirs),ids(their.path("bridges")));
        assertEquals(1,their.path("topics").size());assertEquals(theirTopic.toString(),their.path("topics").get(0).path("id").asString());
        assertEquals(1,their.path("summary").path("understood").asInt());assertEquals(0,their.path("summary").path("confused").asInt());
        for(JsonNode row:recommendations.bridges(otherId)) assertNotEquals(mine,row.path("id").asString());
    }

    @Test void repositoryRowsFollowTheAnswerRules() throws Exception {
        UUID a=note("가",null,"가 노트의 근거 문장이다."),b=note("나",null,"나 노트의 근거 문장이다.");
        Map<String,String> ids=analyze(userId,a,List.of(new Rec("확정",List.of(a,b)),new Rec("혼란",List.of(a,b)),new Rec("앎",List.of(a,b)),new Rec("무응답",List.of(a,b))));
        feedback(ids.get("확정"),"confused");feedback(ids.get("확정"),"understood");
        feedback(ids.get("혼란"),"confused");feedback(ids.get("혼란"),"confused");
        feedback(ids.get("앎"),"known");
        var rows=new LinkedHashMap<String,JsonNode>();
        for(JsonNode row:recommendations.bridges(userId)) assertNull(rows.put(row.path("id").asString(),row));
        assertEquals(3,rows.size());assertFalse(rows.containsKey(ids.get("무응답")));
        assertEquals("understood",rows.get(ids.get("확정")).path("action").asString());
        assertEquals("confused",rows.get(ids.get("혼란")).path("action").asString());
        assertEquals("known",rows.get(ids.get("앎")).path("action").asString());
        assertEquals(answeredAt(ids.get("혼란"),"confused"),java.time.OffsetDateTime.parse(rows.get(ids.get("혼란")).path("answeredAt").asString()).toInstant());
        assertEquals(a.toString(),rows.get(ids.get("확정")).path("a").path("noteId").asString());
        assertEquals(b.toString(),rows.get(ids.get("확정")).path("b").path("noteId").asString());
        assertTrue(rows.get(ids.get("확정")).path("aTopicId").isNull());
    }

    // ---- 도우미 ----

    UUID child(String name,UUID parent) throws Exception {
        return UUID.fromString(json(call("POST","/api/topics",mapper.writeValueAsString(Map.of("name",name,"parentId",parent))).andExpect(status().isCreated())).path("id").asString());
    }
    UUID otherNote(String title,UUID topic,String body) throws Exception {
        var fields=new LinkedHashMap<String,Object>();fields.put("title",title);fields.put("topicId",topic);fields.put("body",body);
        return UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(fields),otherBearer).andExpect(status().isCreated())).path("id").asString());
    }
    void feedback(String id,String action) throws Exception {
        call("POST","/api/recommendations/"+id+"/feedback","{\"action\":\""+action+"\"}").andExpect(status().isNoContent());
    }
    /** 이 추천에 마지막으로 기록한 action 답의 시각. */
    java.time.Instant answeredAt(String id,String action) {
        return jdbc.queryForObject("""
            select f.created_at from recommendation_feedback f join analysis_result r on r.id=f.result_id
            where r.claim_id=? and f.action=? order by f.created_at desc limit 1""",java.sql.Timestamp.class,UUID.fromString(id),action).toInstant();
    }
    static List<String> fields(JsonNode node) { var out=new ArrayList<String>();node.propertyNames().forEach(out::add);return out; }
    static List<String> ids(JsonNode bridges) { return bridges.valueStream().map(b -> b.path("id").asString()).toList(); }
    static void assertTopic(JsonNode topic,UUID id,String name,int notes,int cross,int internal,int confused) {
        assertEquals(id.toString(),topic.path("id").asString());assertEquals(name,topic.path("name").asString());
        assertEquals(notes,topic.path("noteCount").asInt(),name+" noteCount");assertEquals(cross,topic.path("crossCount").asInt(),name+" crossCount");
        assertEquals(internal,topic.path("internalCount").asInt(),name+" internalCount");assertEquals(confused,topic.path("confusedCount").asInt(),name+" confusedCount");
    }
    static void assertSide(JsonNode side,String topicId,String topicName,UUID note,String title) {
        assertEquals(topicId,side.path("topic").path("id").asString());assertEquals(topicName,side.path("topic").path("name").asString());
        assertEquals(note.toString(),side.path("evidence").path("noteId").asString());assertEquals(title,side.path("evidence").path("noteTitle").asString());
    }

    /** 요청 노트로 작업 하나를 만들고 추천 결과를 저장한다. 근거는 각 노트 본문 전체다. 경로 이름 → 추천 id. */
    Map<String,String> analyze(UUID user,UUID requested,List<Rec> recs) {
        work.submit(user,requested);Work job=work.claim();
        var results=new ArrayList<JsonNode>();
        for(Rec rec:recs) {
            ObjectNode r=mapper.createObjectNode();UUID id=UUID.randomUUID();r.put("id",id.toString());r.put("ref",id.toString());r.put("identitySha256",AiResponseValidator.hash(id.toString()));
            r.put("kind","graph");r.put("conclusion","결론-"+rec.label());r.putArray("conditions");r.putArray("trace");
            ObjectNode detail=r.putObject("detail");detail.put("hypothesis",false);
            detail.putObject("path").putArray("concepts").addObject().put("conceptId",UUID.randomUUID().toString()).put("label",rec.label());
            r.put("derivationStatus","conclusion");r.put("soundness","sound");r.putArray("dependsOn");
            var novelty=r.putArray("noveltyNoteIds");var evidence=r.putArray("evidence");
            for(UUID note:rec.notes()) {
                JsonNode doc=job.documents().stream().filter(d -> d.path("noteId").asString().equals(note.toString())).findFirst().orElseThrow();
                novelty.add(note.toString());var e=evidence.addObject();e.set("snapshotId",doc.path("snapshotId"));e.put("claimRef","c"+rec.notes().indexOf(note));
                e.put("startOffset",0);e.put("endOffset",doc.path("body").asString().length());e.put("quote",doc.path("body").asString());
            }
            results.add(r);
        }
        work.complete(job,new PipelineOutput(List.of(),List.of(),results));
        var ids=new LinkedHashMap<String,String>();
        for(Rec rec:recs)
            ids.put(rec.label(),jdbc.queryForObject("select claim_id from analysis_result where user_id=? and job_id=? and conclusion=?",UUID.class,user,job.id(),"결론-"+rec.label()).toString());
        return ids;
    }
}
