package com.example.capstone.candidate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.candidate.config.RecommendationProperties;
import com.example.capstone.candidate.service.RecommendationService;
import com.example.capstone.support.ApiIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 노트별 카드 장수와 검사 결과 순(연결한 노트 제안): connections_home이 켜진 계정만 설정한 장수와 검사 결과 순을 받고,
 * 꺼진 계정의 추천 목록과 추천 작업 조회는 이전과 같다(필드·순서·5장).
 */
@SpringBootTest(properties = {"capstone.ai.execution.readiness-cache=0s", "capstone.ai.enabled=true", "capstone.ai.execution.budget-microunits=1000",
        "capstone.ai.execution.currency=KRW", "capstone.ai.execution.required-profiles=fixture", "capstone.ai.execution.worker-enabled=false",
        "capstone.recommendation.note-card-limit=2", "capstone.developer.emails=dev@example.com"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(RecommendationNoteCardLimitIntegrationTest.PipelineConfig.class)
class RecommendationNoteCardLimitIntegrationTest extends ApiIntegrationSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server = server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only", 2097152); } catch (Exception e) { throw new IllegalStateException(); } }
    static final PipelineOutput EMPTY = new PipelineOutput(List.of(), List.of(), List.of());
    static final AtomicReference<Function<Work, PipelineOutput>> action = new AtomicReference<>(work -> EMPTY);

    @TestConfiguration
    static class PipelineConfig {
        @Bean @Primary AnalysisPipeline pipeline() { return work -> action.get().apply(work); }
    }

    @DynamicPropertySource
    static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url", () -> server.baseUri().toString());
        p.add("capstone.ai.client.service-token", () -> "synthetic-token-only");
    }

    @Autowired AnalysisWorker worker;
    @Autowired RecommendationService recommendations;

    /** 결과 이름 → 기대하는 검사 결과 순(0부터). 아래 표의 결과를 모두 같은 노트(a)가 근거다. */
    private static final List<String> BY_CHECK = List.of("숫자 없음", "같은 확신 새것", "높은 확신", "낮은 확신", "오래됨 조건", "조건 있음");
    /** 가장 새 결과 순 */
    private static final List<String> NEWEST_FIRST = List.of("같은 확신 새것", "숫자 없음", "높은 확신", "낮은 확신", "조건 있음", "오래됨 조건");

    @BeforeEach
    void reset() {
        action.set(w -> EMPTY);
        server.clearRequests();
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
        setFlags(false, "developers");
        jdbc.update("update feature_flag set enabled=false where key='graph_v2'");
    }

    @Test
    void 꺼진_계정은_추천_목록에_새_필드가_없고_작업_조회는_가장_새_것부터_5장이다() throws Exception {
        Fixture f = analyze();
        JsonNode list = json(call("GET", "/api/recommendations", null).andExpect(status().isOk()));
        assertThat(fieldNames(list)).containsExactly("recommendations");
        assertThat(conclusions(list.path("recommendations"))).containsExactlyElementsOf(NEWEST_FIRST);
        for (JsonNode item : list.path("recommendations")) {
            assertThat(item.has("checkRank")).isFalse();
        }
        JsonNode job = json(call("GET", "/api/recommendation-jobs/" + f.job, null).andExpect(status().isOk()));
        assertThat(conclusions(job.path("recommendations"))).containsExactlyElementsOf(NEWEST_FIRST.subList(0, 5));
        // 개발자 계정만 단계이고 이 계정이 개발자가 아니어도 같다.
        setFlags(true, "developers");
        assertThat(fieldNames(json(call("GET", "/api/recommendations", null)))).containsExactly("recommendations");
        assertThat(conclusions(json(call("GET", "/api/recommendation-jobs/" + f.job, null)).path("recommendations"))).hasSize(5);
        // folder_link만 켜진 계정도 영향이 없다.
        setFlags(false, "all");
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='folder_link'");
        assertThat(fieldNames(json(call("GET", "/api/recommendations", null)))).containsExactly("recommendations");
        assertThat(conclusions(json(call("GET", "/api/recommendation-jobs/" + f.job, null)).path("recommendations"))).hasSize(5);
    }

    @Test
    void 켜진_계정은_장수와_검사_결과_순을_받고_목록의_순서는_그대로다() throws Exception {
        Fixture f = analyze();
        List<String> before = ids(json(call("GET", "/api/recommendations", null)).path("recommendations"));
        setFlags(true, "all");
        JsonNode list = json(call("GET", "/api/recommendations", null).andExpect(status().isOk()));
        assertThat(list.path("noteCardLimit").asInt()).isEqualTo(2);
        assertThat(ids(list.path("recommendations"))).containsExactlyElementsOf(before);
        assertThat(conclusions(list.path("recommendations"))).containsExactlyElementsOf(NEWEST_FIRST);
        var ranks = new ArrayList<Integer>();
        for (JsonNode item : list.path("recommendations")) {
            ranks.add(item.path("checkRank").asInt());
            assertThat(item.path("checkRank").asInt()).isEqualTo(BY_CHECK.indexOf(item.path("conclusion").asString()));
        }
        assertThat(ranks).containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5);

        JsonNode job = json(call("GET", "/api/recommendation-jobs/" + f.job, null).andExpect(status().isOk()));
        assertThat(conclusions(job.path("recommendations"))).containsExactly("숫자 없음", "같은 확신 새것");
        for (JsonNode card : job.path("recommendations")) {
            assertThat(card.has("checkRank")).isFalse();
            assertThat(card.path("evidenceA").path("noteId").asString()).isEqualTo(f.a.toString());
        }
        // 같은 계정이 켜져 있어도 MCP 추천 도구가 쓰는 조회는 지금처럼 가장 새 것부터 5장이다.
        var mcp = recommendations.getConclusions(userId, UUID.fromString(f.job));
        assertThat(mcp.recommendations().stream().map(card -> card.conclusion()).toList()).containsExactlyElementsOf(NEWEST_FIRST.subList(0, 5));
    }

    @Test
    void 모양이_다른_결과가_섞여도_꺼진_계정은_그대로이고_켜진_계정은_순위를_안정적으로_준다() throws Exception {
        Fixture f = analyze();
        // 그래프 v2의 답 대기 집계는 추천 조회를 그대로 쓰므로 graph_v2도 켜서 본다(이 플래그는 connections_home과 따로다).
        jdbc.update("update feature_flag set enabled=true, audience='all' where key='graph_v2'");
        // 조건 목록이 배열이 아닌 행, 검사 판정이 없는 행(도출 결과 모양), 확신도가 문자열인 행.
        jdbc.update("update analysis_result set conditions='\"문자열\"'::jsonb where conclusion='조건 있음'");
        jdbc.update("update analysis_result set detail=detail-'assessment' where conclusion='높은 확신'");
        jdbc.update("update analysis_result set detail=jsonb_set(detail,'{assessment,bridge,verdicts,0,confidence}','\"0.1\"'::jsonb) where conclusion='같은 확신 새것'");

        // 꺼진 계정: 목록 필드, 가장 새 결과 순, 작업 조회 5장, 그래프의 답 대기 수가 그대로다.
        JsonNode off = json(call("GET", "/api/recommendations", null).andExpect(status().isOk()));
        assertThat(fieldNames(off)).containsExactly("recommendations");
        assertThat(conclusions(off.path("recommendations"))).containsExactlyElementsOf(NEWEST_FIRST);
        assertThat(conclusions(json(call("GET", "/api/recommendation-jobs/" + f.job, null)).path("recommendations"))).containsExactlyElementsOf(NEWEST_FIRST.subList(0, 5));
        assertThat(json(call("GET", "/api/graph/bridges", null).andExpect(status().isOk())).path("summary").path("pending").asInt()).isEqualTo(6);

        // 켜진 계정: 값이 이상한 행은 확신도 1(또는 무시)로 보고 순위는 겹치지 않는다. 목록 순서, 그래프, MCP 추천 도구의 조회는 그대로다.
        setFlags(true, "all");
        JsonNode on = json(call("GET", "/api/recommendations", null).andExpect(status().isOk()));
        assertThat(conclusions(on.path("recommendations"))).containsExactlyElementsOf(NEWEST_FIRST);
        // 확신도 1: 숫자 없음·높은 확신(판정 없음), 0.99: 조건 있음(배열이 아니라 조건 없음으로 본다), 0.9: 같은 확신 새것(문자열 확신도는 무시), 0.6: 낮은 확신, 조건이 있는 오래됨 조건은 마지막
        var rankOf = new java.util.HashMap<String, Integer>();
        for (JsonNode item : on.path("recommendations")) { rankOf.put(item.path("conclusion").asString(), item.path("checkRank").asInt()); }
        assertThat(rankOf).containsExactlyInAnyOrderEntriesOf(Map.of("숫자 없음", 0, "높은 확신", 1, "조건 있음", 2, "같은 확신 새것", 3, "낮은 확신", 4, "오래됨 조건", 5));
        assertThat(conclusions(json(call("GET", "/api/recommendation-jobs/" + f.job, null)).path("recommendations"))).containsExactly("숫자 없음", "높은 확신");
        assertThat(json(call("GET", "/api/graph/bridges", null).andExpect(status().isOk())).path("summary").path("pending").asInt()).isEqualTo(6);
        var mcp = recommendations.getConclusions(userId, UUID.fromString(f.job));
        assertThat(mcp.recommendations().stream().map(card -> card.conclusion()).toList()).containsExactlyElementsOf(NEWEST_FIRST.subList(0, 5));
    }

    @Test
    void 개발자_계정만_단계에서는_개발자_계정만_새_필드를_받는다() throws Exception {
        Fixture f = analyze();
        setFlags(true, "developers");
        AppUser dev = users.saveAndFlush(new AppUser("dev@example.com", "개발자", Instant.now()));
        assertThat(json(call("GET", "/api/recommendations", null)).has("noteCardLimit")).isFalse();
        assertThat(json(call("GET", "/api/recommendations", null, tokens.issue(dev.getId()))).has("noteCardLimit")).isTrue();
        assertThat(f.job).isNotNull();
    }

    @Test
    void 다른_사용자의_추천은_순위에_섞이지_않는다() throws Exception {
        analyze();
        setFlags(true, "all");
        JsonNode theirs = json(call("GET", "/api/recommendations", null, otherBearer).andExpect(status().isOk()));
        assertThat(theirs.path("recommendations")).isEmpty();
        assertThat(theirs.path("noteCardLimit").asInt()).isEqualTo(2);
    }

    @Test
    void 장수_설정은_1부터_5까지로_맞추고_기본값은_1이다() {
        assertThat(new RecommendationProperties(0).cardLimit()).isEqualTo(1);
        assertThat(new RecommendationProperties(3).cardLimit()).isEqualTo(3);
        assertThat(new RecommendationProperties(9).cardLimit()).isEqualTo(5);
        assertThat(Binder.get(new MockEnvironment()).bindOrCreate("capstone.recommendation", RecommendationProperties.class).cardLimit()).isEqualTo(1);
    }

    /** 노트 a를 근거로 하는 추천 6개를 만들고 가장 새 결과 순이 검사 결과 순과 다르게 만든 뒤 그 작업의 id를 준다. */
    private Fixture analyze() throws Exception {
        UUID a = note("재시도 정책", null, "클라이언트는 응답 시간이 초과되면 요청을 재전송한다.");
        UUID b = note("멱등성", null, "멱등한 연산은 여러 번 실행해도 결과가 같다.");
        UUID c = note("인덱스", null, "인덱스는 조회를 빠르게 한다.");
        action.set(w -> new PipelineOutput(List.of(), List.of(), List.of(
                result(w, List.of(a, b), "조건 있음", true, 0.99, 0.99, 0.99),
                result(w, List.of(a, c), "낮은 확신", false, 0.9, 0.6, 0.8),
                result(w, List.of(a, b), "높은 확신", false, 0.95, 0.9, 0.92),
                result(w, List.of(a, c), "숫자 없음", false),
                result(w, List.of(a, b), "같은 확신 새것", false, 0.9, 0.9, 0.95),
                result(w, List.of(a, c), "오래됨 조건", true, 1.0, 1.0, 1.0))));
        String job = request(a).path("id").asString();
        ready();
        assertThat(worker.runOne()).isTrue();
        // 한 작업이 만든 결과의 시각은 같으므로 가장 새 결과 순을 시각으로 정한다.
        for (int i = 0; i < NEWEST_FIRST.size(); i++) {
            jdbc.update("update analysis_result set created_at=now()-?*interval '1 minute' where conclusion=?", i + 1, NEWEST_FIRST.get(i));
        }
        return new Fixture(a, job);
    }

    private record Fixture(UUID a, String job) { }

    private static List<String> conclusions(JsonNode items) {
        var out = new ArrayList<String>();
        items.forEach(item -> out.add(item.path("conclusion").asString()));
        return out;
    }

    private static List<String> ids(JsonNode items) {
        var out = new ArrayList<String>();
        items.forEach(item -> out.add(item.path("id").asString()));
        return out;
    }

    private static List<String> fieldNames(JsonNode node) {
        var out = new ArrayList<String>();
        node.propertyNames().forEach(out::add);
        return out;
    }

    private void setFlags(boolean home, String audience) {
        jdbc.update("update feature_flag set enabled=?, audience=? where key='connections_home'", home, audience);
        jdbc.update("update feature_flag set enabled=false, audience='developers' where key='folder_link'");
    }

    private JsonNode request(UUID note) throws Exception {
        ready();
        return json(call("POST", "/api/notes/" + note + "/recommendation-jobs", null).andExpect(status().isAccepted()));
    }

    private void ready() {
        server.enqueue(new ScriptedAiServer.Reply(200, "{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"fixture\"]}", Map.of()));
    }

    /** confidences는 매개 개념 판정 하나와 간선 판정 둘의 확신도다. 없으면 판정에 숫자가 없는 결과다. */
    private ObjectNode result(Work job, List<UUID> notes, String conclusion, boolean withCondition, double... confidences) {
        ObjectNode r = mapper.createObjectNode();
        UUID id = UUID.randomUUID();
        r.put("id", id.toString()); r.put("ref", id.toString()); r.put("identitySha256", AiResponseValidator.hash(id.toString()));
        r.put("kind", "graph"); r.put("conclusion", conclusion);
        var conditions = r.putArray("conditions");
        if (withCondition) { conditions.add("조건 문장"); }
        r.putArray("trace");
        // GraphAnalysisPipeline이 저장하는 모양: 검사 판정은 detail.assessment 아래, 경로와 가설 표시는 detail 최상위에 있다.
        ObjectNode detail = r.putObject("detail");
        detail.put("hypothesis", false);
        ObjectNode path = detail.putObject("path");
        var concepts = path.putArray("concepts");
        for (String label : List.of("재시도", "멱등성", conclusion)) { concepts.addObject().put("conceptId", UUID.randomUUID().toString()).put("label", label); }
        ObjectNode assessment = detail.putObject("assessment");
        assessment.set("path", path.deepCopy());
        if (confidences.length == 3) {
            assessment.putObject("bridge").putArray("verdicts").addObject().put("pairId", "bridge").put("decision", "same").put("confidence", confidences[0]).put("reason", "같다");
            var edges = assessment.putObject("edges").putArray("verdicts");
            edges.addObject().put("edgeId", UUID.randomUUID().toString()).put("outcome", "entailed").put("confidence", confidences[1]).put("reason", "근거");
            edges.addObject().put("edgeId", UUID.randomUUID().toString()).put("outcome", "entailed").put("confidence", confidences[2]).put("reason", "근거");
        }
        r.put("derivationStatus", "conclusion"); r.put("soundness", "sound"); r.putArray("dependsOn");
        var novelty = r.putArray("noveltyNoteIds");
        var evidence = r.putArray("evidence");
        for (UUID note : notes) {
            JsonNode doc = job.documents().stream().filter(d -> d.path("noteId").asString().equals(note.toString())).findFirst().orElseThrow();
            novelty.add(note.toString());
            var e = evidence.addObject();
            e.set("snapshotId", doc.path("snapshotId")); e.put("claimRef", "c" + notes.indexOf(note)); e.put("startOffset", 0);
            e.put("endOffset", doc.path("body").asString().length()); e.put("quote", doc.path("body").asString());
        }
        return r;
    }
}
