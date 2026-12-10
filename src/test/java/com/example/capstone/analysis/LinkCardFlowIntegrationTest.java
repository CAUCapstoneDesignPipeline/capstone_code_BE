package com.example.capstone.analysis;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.analysis.client.AiLinkReferences;
import com.example.capstone.analysis.domain.LinkCard;
import com.example.capstone.analysis.service.LinkCardPublisher;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.analysis.worker.LinkCardWorker;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 연결형 카드 실행을 분석 작업의 완료부터 카드 게시까지 잇는다(docs #92). AI 응답은 계약 예시(api/examples/link-cards)를 요청에 맞춰 돌려주는 대역이 낸다.
 * 노트 두 개를 분석하면 실행이 줄에 들어가고 카드가 저장 인터페이스(가짜 LinkCardPublisher)로 넘어가는지, 플래그가 꺼진 사용자는 줄에 들어가지 않는지,
 * 다른 사용자의 문장이 후보에 섞이지 않는지, 이미 답한 쌍은 다시 만들지 않는지 본다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.link-cards.readiness-cache=0s","capstone.ai.client.retry-base=0s"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class LinkCardFlowIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static final ObjectMapper json=new ObjectMapper();
    /** 연결형 카드 세 경로가 받은 요청(경로, 본문). */
    static final List<String[]> linkRequests=new CopyOnWriteArrayList<>();
    static Path policy() { try { Path path=Files.createTempFile("synthetic-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }

    /** 저장 인터페이스의 가짜 구현. 저장소(B1)가 붙어도 이 시험에서는 이것을 쓴다. */
    static final class RecordingPublisher implements LinkCardPublisher {
        record Published(UUID user,UUID job,List<LinkCard> cards) { }
        final List<Published> published=new CopyOnWriteArrayList<>();
        volatile Set<String> answered=Set.of();
        @Override public void publish(UUID userId,UUID jobId,List<LinkCard> cards) { published.add(new Published(userId,jobId,List.copyOf(cards))); }
        @Override public Set<String> answeredPairFingerprints(UUID userId) { return answered; }
    }
    @TestConfiguration static class Publisher {
        @Bean @Primary RecordingPublisher recordingLinkCardPublisher() { return new RecordingPublisher(); }
    }

    @Autowired AnalysisWorker worker;
    @Autowired LinkCardWorker linkWorker;
    @Autowired RecordingPublisher publisher;

    static final String A_BODY=example("sentences-request.json").path("note").path("body").asString();
    static final String B_BODY="# HTTP 메서드\n\n멱등한 연산은 여러 번 실행해도 한 번 실행한 것과 결과가 같다.\n\n데드락은 두 트랜잭션이 서로가 가진 잠금을 기다리며 멈춘 상태다.\n";
    /** 다른 사용자의 노트. 같은 신호가 나오는 글이지만 이 사용자의 후보가 되면 안 된다. */
    static final String FOREIGN_TEXT="멱등한 요청은 여러 번 보내도 한 번 보낸 것과 결과가 같다.";

    @BeforeEach void reset() {
        linkRequests.clear();publisher.published.clear();publisher.answered=Set.of();server.requests.clear();server.paths.clear();
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
        jdbc.update("delete from analysis_link_run where status in ('queued','running')");
        install(server);
        flag(true);
    }

    @Test void 노트_두_개를_분석하면_실행이_줄에_들어가고_카드가_저장된다() throws Exception {
        // 다른 사용자의 노트도 색인돼 있다(같은 신호가 나오는 문장).
        UUID foreign=note("남의 노트",null,"# 남의 노트\n\n"+FOREIGN_TEXT+"\n",otherBearer);
        analyze(foreign,otherBearer);
        assertEquals(1,jdbc.queryForObject("select count(*) from note_link_sentence where note_id=?",Integer.class,foreign));
        linkRequests.clear();

        UUID network=topic("네트워크"),web=topic("웹");
        UUID a=note("재시도 정책",network,A_BODY),b=note("HTTP 메서드",web,B_BODY);
        UUID first=analyze(b,bearer);
        assertEquals(List.of("completed","0"),run(first,"status","cards"),"상대 노트가 아직 색인되지 않았다");
        UUID job=submit(a,bearer);
        assertTrue(worker.runOne());
        assertEquals("queued",run(job,"status").getFirst());
        assertEquals("pending",job(job).path("linkStatus").asString());
        for(int i=0;i<5 && linkWorker.runOne();i++) { }

        assertEquals(List.of("completed","2","4","1","1","1"),run(job,"status","sentences","candidates","useful","attempts","cards"));
        assertEquals("completed",job(job).path("linkStatus").asString());
        assertEquals(1,publisher.published.size());
        var published=publisher.published.getFirst();
        assertEquals(userId,published.user());assertEquals(job,published.job());assertEquals(1,published.cards().size());
        LinkCard card=published.cards().getFirst();
        JsonNode ready=example("card-response-ready.json");
        assertEquals(a,card.a().noteId());assertEquals(b,card.b().noteId());
        assertEquals("클라이언트는 응답 시간이 초과되면 같은 요청을 재전송한다.",card.a().quote());
        assertEquals(card.a().quote(),A_BODY.substring(card.a().startOffset(),card.a().endOffset()));
        assertEquals(card.b().quote(),B_BODY.substring(card.b().startOffset(),card.b().endOffset()));
        assertEquals(ready.path("conclusion").asString(),card.conclusion());
        assertEquals(ready.path("sources").get(0).path("sourceUrl").asString(),card.source().url(),"첫 출처 하나만 넘긴다");
        assertEquals("derived",card.reach());assertEquals(List.of(),card.warnings());
        assertEquals(AiLinkReferences.fingerprint(AiLinkReferences.sentenceId(a,"재전송",card.a().quote()).toString(),
                AiLinkReferences.sentenceId(b,"멱등성",card.b().quote()).toString()),card.pairFingerprint());

        // 다른 사용자의 문장은 선별·카드 요청 어디에도 나오지 않는다.
        for(String[] request:linkRequests) {
            assertFalse(request[1].contains(FOREIGN_TEXT),request[0]);
            assertFalse(request[1].contains(foreign.toString()),request[0]);
        }
        JsonNode screened=last("/link-cards/pair-screenings");
        assertEquals(4,screened.path("pairs").size());

        // 같은 노트를 다시 분석하면 색인은 다시 만들지 않고, 이미 답한 쌍은 후보에서 빠진다.
        publisher.answered=Set.of(card.pairFingerprint());linkRequests.clear();publisher.published.clear();
        UUID again=analyze(a,bearer);
        assertTrue(linkRequests.stream().noneMatch(r->r[0].equals("/link-cards/sentences")),"본문이 같으면 문장을 다시 뽑지 않는다");
        assertEquals(List.of("completed","3","0","0"),run(again,"status","candidates","attempts","cards"));
        assertTrue(linkRequests.stream().noneMatch(r->r[0].equals("/link-cards/cards")),"useful인 쌍이 이미 답한 쌍이라 카드를 만들지 않는다");
        assertTrue(publisher.published.isEmpty());
    }

    @Test void 플래그가_꺼진_사용자는_줄에_들어가지_않는다() throws Exception {
        flag(false);
        UUID network=topic("네트워크");
        UUID a=note("재시도 정책",network,A_BODY);
        UUID job=submit(a,bearer);
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_link_run where job_id=?",Integer.class,job));
        assertFalse(linkWorker.runOne());
        assertFalse(job(job).has("linkStatus"));
        assertTrue(linkRequests.isEmpty());
        assertEquals(0,jdbc.queryForObject("select count(*) from note_link_sentence_index where note_id=?",Integer.class,a));
    }

    @Test void AI가_이_기능을_꺼_두면_실행을_AI_UNAVAILABLE로_닫는다() throws Exception {
        server.handlers.put("/health/ready",exchange->{ exchange.getRequestBody().readAllBytes();send(exchange,200,readiness(false)); });
        UUID a=note("재시도 정책",null,A_BODY);
        UUID job=submit(a,bearer);
        assertTrue(worker.runOne());
        assertTrue(linkWorker.runOne());
        assertEquals(List.of("skipped","AI_UNAVAILABLE"),run(job,"status","reason"));
        assertTrue(linkRequests.isEmpty());
        assertEquals("completed",job(job).path("linkStatus").asString());
    }

    @Test void 카드_만들기는_다시_보내지_않고_호출마다_한도를_쓴다() throws Exception {
        UUID network=topic("네트워크"),web=topic("웹");
        UUID b=note("HTTP 메서드",web,B_BODY);analyze(b,bearer);
        fail(server,"/link-cards/cards",503,"SERVICE_UNAVAILABLE");linkRequests.clear();
        UUID a=note("재시도 정책",network,A_BODY);
        UUID job=analyze(a,bearer);
        assertEquals(1,linkRequests.stream().filter(r->r[0].equals("/link-cards/cards")).count(),"503이어도 카드 만들기는 한 번만 보낸다");
        assertEquals(List.of("failed","AI_UNAVAILABLE","1"),run(job,"status","reason","attempts"));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_link_call where job_id=?",Integer.class,job));
    }

    @Test void 하루_한도는_한국_시간_자정을_기준으로_부른_시각으로_센다() throws Exception {
        UUID a=note("재시도 정책",null,A_BODY);UUID job=submit(a,bearer);assertTrue(worker.runOne());
        String midnight="(date_trunc('day',clock_timestamp() at time zone 'Asia/Seoul') at time zone 'Asia/Seoul')";
        // 어제 시작한 실행이 자정 직전과 자정에 한 번씩 불렀다. 자정 직전 호출은 어제 몫이고 자정의 호출은 오늘 몫이다.
        jdbc.update("update analysis_link_run set status='completed',reason=null,started_at="+midnight+"-interval '1 hour',finished_at=clock_timestamp() where job_id=?",job);
        jdbc.update("insert into analysis_link_call(user_id,job_id,called_at) values(?,?,"+midnight+"-interval '1 microsecond'),(?,?,"+midnight+")",userId,job,userId,job);
        assertEquals(1,used(userId));
        jdbc.update("insert into analysis_link_call(user_id,job_id,called_at) values(?,?,clock_timestamp())",userId,job);
        assertEquals(2,used(userId));
        assertEquals(0,used(otherId),"다른 사용자의 호출은 세지 않는다");
        // 오늘 한도를 다 쓴 사용자의 실행은 돌리지 않고 닫는다.
        jdbc.update("insert into analysis_link_call(user_id,job_id,called_at) select cast(? as uuid),cast(? as uuid),clock_timestamp() from generate_series(1,28)",userId,job);
        UUID next=submit(note("다른 노트",null,B_BODY),bearer);assertTrue(worker.runOne());
        assertTrue(linkWorker.runOne());
        assertEquals(List.of("skipped","DAILY_LIMIT"),run(next,"status","reason"));
    }

    @Test void 카드_만들기가_재시도_가능한_AI_오류를_받으면_건너뛰지_않고_AI_UNAVAILABLE로_멈춘다() throws Exception {
        UUID network=topic("네트워크"),web=topic("웹");
        UUID b=note("HTTP 메서드",web,B_BODY);analyze(b,bearer);
        for(var error:new Object[][]{{502,"MODEL_PROVIDER_ERROR"},{500,"INTERNAL"}}) {
            fail(server,"/link-cards/cards",(int)error[0],(String)error[1]);linkRequests.clear();
            UUID a=note("재시도 정책 "+error[1],network,A_BODY);
            UUID job=analyze(a,bearer);
            assertEquals(1,linkRequests.stream().filter(r->r[0].equals("/link-cards/cards")).count(),"카드 만들기는 한 번만 보낸다");
            assertEquals(List.of("failed","AI_UNAVAILABLE","1"),run(job,"status","reason","attempts"),(String)error[1]);
        }
    }

    @Test void 카드_만들기의_응답이_계약에_맞지_않으면_그_쌍만_건너뛴다() throws Exception {
        UUID network=topic("네트워크"),web=topic("웹");
        UUID b=note("HTTP 메서드",web,B_BODY);analyze(b,bearer);
        fail(server,"/link-cards/cards",502,"INVALID_MODEL_OUTPUT");linkRequests.clear();
        UUID a=note("재시도 정책",network,A_BODY);
        UUID job=analyze(a,bearer);
        assertEquals(List.of("completed","1","0"),run(job,"status","attempts","cards"));
        assertTrue(publisher.published.isEmpty());
    }

    @Test void 문장_색인이_연달아_실패한_노트는_본문이_바뀔_때까지_다시_부르지_않는다() throws Exception {
        fail(server,"/link-cards/sentences",502,"INVALID_MODEL_OUTPUT");
        UUID a=note("재시도 정책",null,A_BODY);
        for(int i=0;i<3;i++) assertEquals(List.of("failed","INVALID_RESPONSE"),run(analyze(a,bearer),"status","reason"));
        assertEquals(List.of("failed","3"),index(a));
        linkRequests.clear();
        assertEquals(List.of("failed","INDEX_FAILED"),run(analyze(a,bearer),"status","reason"));
        assertTrue(linkRequests.isEmpty());
    }

    // ---- 도우미 ----

    @Autowired com.example.capstone.analysis.repository.LinkRunRepository linkRuns;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;
    private int used(UUID user) { return transaction.execute(status->linkRuns.usedToday(user)); }
    private List<String> index(UUID note) {
        var row=jdbc.queryForMap("select status,attempts from note_link_sentence_index where note_id=?",note);return List.of(String.valueOf(row.get("status")),String.valueOf(row.get("attempts")));
    }

    private void flag(boolean enabled) {
        jdbc.update("insert into feature_flag(key,enabled,audience) values('link_cards',?,'all') on conflict(key) do update set enabled=excluded.enabled,audience=excluded.audience",enabled);
    }
    private UUID note(String title,UUID topic,String body,String token) throws Exception {
        var fields=new java.util.LinkedHashMap<String,Object>();fields.put("title",title);fields.put("topicId",topic);fields.put("body",body);
        return UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(fields),token).andExpect(status().isCreated())).path("id").asString());
    }
    private UUID submit(UUID note,String token) throws Exception {
        return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null,token).andExpect(status().isAccepted())).path("id").asString());
    }
    /** 분석 worker로 작업을 완료하고 연결형 카드 worker로 대기 중인 실행을 모두 돌린다. */
    private UUID analyze(UUID note,String token) throws Exception {
        UUID job=submit(note,token);
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job),
                ()->jdbc.queryForObject("select coalesce(failure_code,lifecycle_state) from analysis_job where id=?",String.class,job));
        for(int i=0;i<5 && linkWorker.runOne();i++) { }
        return job;
    }
    private List<String> run(UUID job,String... columns) {
        var row=jdbc.queryForMap("select * from analysis_link_run where job_id=?",job);
        var out=new ArrayList<String>();for(String column:columns) out.add(String.valueOf(row.get(column)));return out;
    }
    private JsonNode job(UUID job) throws Exception { return json(call("GET","/api/recommendation-jobs/"+job,null).andExpect(status().isOk())); }
    private static JsonNode last(String path) {
        for(int i=linkRequests.size()-1;i>=0;i--) if(linkRequests.get(i)[0].equals(path)) return json.readTree(linkRequests.get(i)[1]);
        throw new AssertionError("no request to "+path);
    }

    // ---- AI 대역: 계약 예시를 요청에 맞춰 돌려준다 ----

    interface Responder { JsonNode respond(JsonNode request); }
    /** 연결형 카드 세 경로와 readiness를 계약 예시로 답하게 한다. */
    static void install(SyntheticPipelineServer server) {
        server.handlers.put("/health/ready",LinkCardFlowIntegrationTest::ready);
        server.handlers.put("/link-cards/sentences",exchange->reply(exchange,LinkCardFlowIntegrationTest::sentences));
        server.handlers.put("/link-cards/pair-screenings",exchange->reply(exchange,LinkCardFlowIntegrationTest::screen));
        server.handlers.put("/link-cards/cards",exchange->reply(exchange,LinkCardFlowIntegrationTest::card));
    }
    /** 이 경로의 요청을 기록하고 상태 status의 AI 오류(code)로 답한다. */
    static void fail(SyntheticPipelineServer server,String path,int status,String code) {
        server.handlers.put(path,exchange->{
            String body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);linkRequests.add(new String[]{path,body});
            send(exchange,status,"{\"error\":{\"code\":\""+code+"\",\"message\":\"x\",\"retryable\":true,\"requestId\":\"x\"}}");
        });
    }
    static void reply(HttpExchange exchange,Responder responder) throws java.io.IOException {
        String path=exchange.getRequestURI().getPath().replaceFirst("^/internal/v1","");
        String body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
        linkRequests.add(new String[]{path,body});
        JsonNode request=json.readTree(body);
        ObjectNode response=(ObjectNode)responder.respond(request);
        response.set("context",request.path("context"));
        ((ObjectNode)response.path("meta")).put("profileVersion",request.path("profileVersion").asString()).put("provider","fixture");
        send(exchange,200,json.writeValueAsString(response));
    }
    static void send(HttpExchange exchange,int status,String body) throws java.io.IOException {
        byte[] raw=body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status,raw.length);exchange.getResponseBody().write(raw);exchange.close();
    }
    static void ready(HttpExchange exchange) throws java.io.IOException { exchange.getRequestBody().readAllBytes();send(exchange,200,readiness(true)); }
    static String readiness(boolean link) {
        var profiles=new ArrayList<>(List.of("extract-det-3","embeddings-bge-m3-1","merge-det-1","bridges-det-1","edges-det-1","explain-llm-8","explanation-det-3","links-det-1","facts-llm-3","derive-sound-1","explanation-hybrid-3"));
        if(link) profiles.addAll(List.of("link-sentences-student-1","link-screen-llm-1","link-card-llm-1"));
        ObjectNode ready=json.createObjectNode().put("status","ready").put("schemaVersion","1.0");ready.set("profileVersions",json.valueToTree(profiles));
        return ready.toString();
    }
    /** 예시 응답의 문장과 예시 선별 요청의 상대 문장, 다른 사용자의 문장 가운데 본문에 있는 것을 문장으로 낸다. */
    static JsonNode sentences(JsonNode request) {
        ObjectNode response=(ObjectNode)example("sentences-response.json").deepCopy();ArrayNode out=response.putArray("sentences");
        var table=new ArrayList<String[]>();
        for(JsonNode s:example("sentences-response.json").path("sentences")) table.add(new String[]{s.path("keyword").asString(),s.path("quote").asString()});
        for(JsonNode pair:example("screen-request.json").path("pairs")) table.add(new String[]{pair.path("b").path("keyword").asString(),pair.path("b").path("text").asString()});
        table.add(new String[]{"멱등성",FOREIGN_TEXT});
        String body=request.path("note").path("body").asString();var seen=new java.util.HashSet<String>();
        for(String[] row:table) {
            int at=body.indexOf(row[1]);if(at<0 || !seen.add(row[1])) continue;
            String text=AiLinkReferences.text(row[1]);
            ObjectNode s=out.addObject().put("ordinal",out.size()-1).put("keyword",row[0]);s.putArray("aliases");
            s.put("text",text).put("startOffset",at).put("endOffset",at+row[1].length()).put("quote",row[1]).put("confidence",0.8);
            s.set("terms",json.valueToTree(AiLinkReferences.terms(text)));
        }
        ((ObjectNode)response.path("excluded")).put("unreadable",0);
        return response;
    }
    /** 예시 선별 요청의 두 글이 같은 쌍에는 예시 응답의 라벨을, 그 밖에는 unrelated를 준다. */
    static JsonNode screen(JsonNode request) {
        ObjectNode response=(ObjectNode)example("screen-response.json").deepCopy();ArrayNode out=response.putArray("results");
        JsonNode exampleRequest=example("screen-request.json"),exampleResponse=example("screen-response.json");
        for(JsonNode pair:request.path("pairs")) {
            String label="unrelated",conclusion="";
            for(int i=0;i<exampleRequest.path("pairs").size();i++) {
                JsonNode known=exampleRequest.path("pairs").get(i);
                if(known.path("a").path("text").equals(pair.path("a").path("text")) && known.path("b").path("text").equals(pair.path("b").path("text"))) {
                    label=exampleResponse.path("results").get(i).path("label").asString();conclusion=exampleResponse.path("results").get(i).path("conclusion").asString();
                }
            }
            out.addObject().put("pairId",pair.path("pairId").asString()).put("label",label).put("conclusion",conclusion);
        }
        return response;
    }
    /** 예시의 ready 카드. 지문은 요청의 문장 id로 다시 계산한다. */
    static JsonNode card(JsonNode request) {
        ObjectNode response=(ObjectNode)example("card-response-ready.json").deepCopy();
        JsonNode a=request.path("a"),b=request.path("b");
        response.put("fingerprint",AiLinkReferences.fingerprint(a.path("sentenceId").asString(),b.path("sentenceId").asString()));
        response.put("basisHash",AiLinkReferences.basisHash(a.path("sentenceId").asString(),a.path("text").asString(),b.path("sentenceId").asString(),b.path("text").asString()));
        return response;
    }
    static JsonNode example(String file) {
        try(var in=LinkCardFlowIntegrationTest.class.getResourceAsStream("/ai-contract/link-cards/"+file)) { return json.readTree(in); }
        catch(java.io.IOException e) { throw new IllegalStateException(e); }
    }
}
