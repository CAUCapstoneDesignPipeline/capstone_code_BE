package com.example.capstone.analysis;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.client.AiOperation;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.client.AiSchemaValidator;
import com.example.capstone.analysis.config.AiClientProperties;
import com.example.capstone.analysis.support.ScriptedAiServer;
import static org.junit.jupiter.api.Assertions.*;

class AiHttpClientTest {
    private static final String TOKEN = "synthetic-service-token-only";
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final AiSchemaValidator schemas = new AiSchemaValidator(mapper);
    private final AiResponseValidator validator = new AiResponseValidator(schemas);
    private JsonNode fixture() throws Exception {
        try (var in = getClass().getResourceAsStream("/ai-contract/facts-normal.json")) { return mapper.readTree(in); }
    }
    private AiHttpClient client(ScriptedAiServer server, String token, Duration timeout) {
        var env = new MockEnvironment(); env.setActiveProfiles("test");
        return new AiHttpClient(new AiClientProperties(server.baseUri().toString(), token, null,
                Duration.ofSeconds(1), timeout, timeout, 3, 2, Duration.ZERO), mapper, schemas, validator, env);
    }
    @Test void retriesAvailabilityWithIdenticalPayloadAndLogicalRequestId() throws Exception {
        var f = fixture();
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
            server.enqueue(new ScriptedAiServer.Reply(503, "<html>maintenance</html>", Map.of()));
            server.enqueue(new ScriptedAiServer.Reply(200, f.path("response").toString(), Map.of()));
            var result = client(server, TOKEN, Duration.ofSeconds(2)).call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5));
            var first = server.takeRequest(Duration.ofSeconds(1)); var second = server.takeRequest(Duration.ofSeconds(1));
            assertEquals(2, result.attempts()); assertArrayEquals(first.body(), second.body());
            assertEquals(first.requestId(), second.requestId()); assertNotEquals(first.attemptId(), second.attemptId());
            assertEquals(f.path("response"), result.body()); assertFalse(result.toString().contains("알고리즘"));
        }
    }
    @Test void modelTimeoutIsRetriedAndReportedAsTimeout() throws Exception {
        var f = fixture();
        String timeout = "{\"error\":{\"code\":\"MODEL_TIMEOUT\",\"retryable\":true}}";
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
            server.enqueue(new ScriptedAiServer.Reply(504, timeout, Map.of()));
            server.enqueue(new ScriptedAiServer.Reply(200, f.path("response").toString(), Map.of()));
            var result = client(server, TOKEN, Duration.ofSeconds(2)).call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5));
            assertEquals(2, result.attempts()); assertEquals(f.path("response"), result.body());
        }
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
            for (int i = 0; i < 3; i++) server.enqueue(new ScriptedAiServer.Reply(504, timeout, Map.of()));
            var error = assertThrows(AiCallException.class, () -> client(server, TOKEN, Duration.ofSeconds(2))
                    .call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5)));
            assertEquals(AiCallException.Reason.TIMEOUT, error.reason());
        }
    }
    private static String aiError(String code, boolean retryable) {
        return "{\"error\":{\"code\":\"" + code + "\",\"message\":\"x\",\"retryable\":" + retryable + ",\"requestId\":\"x\"}}";
    }
    @Test void retryableServerErrorsAreRetriedAndReportedAsUnavailable() throws Exception {
        var f = fixture();
        for (var error : new Object[][]{{500, "INTERNAL"}, {502, "MODEL_PROVIDER_ERROR"}}) {
            int status = (int) error[0]; String code = (String) error[1];
            try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
                server.enqueue(new ScriptedAiServer.Reply(status, aiError(code, true), Map.of()));
                server.enqueue(new ScriptedAiServer.Reply(200, f.path("response").toString(), Map.of()));
                var result = client(server, TOKEN, Duration.ofSeconds(2)).call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5));
                assertEquals(2, result.attempts(), code); assertEquals(f.path("response"), result.body(), code);
                var first = server.takeRequest(Duration.ofSeconds(1)); var second = server.takeRequest(Duration.ofSeconds(1));
                assertArrayEquals(first.body(), second.body(), code); assertEquals(first.requestId(), second.requestId(), code);
            }
            // 세 번 모두 같은 오류면 재시도 가능한 UNAVAILABLE로 끝난다(INVALID_RESPONSE가 아니다).
            try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
                for (int i = 0; i < 3; i++) server.enqueue(new ScriptedAiServer.Reply(status, aiError(code, true), Map.of()));
                var failure = assertThrows(AiCallException.class, () -> client(server, TOKEN, Duration.ofSeconds(2))
                        .call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5)));
                assertEquals(AiCallException.Reason.UNAVAILABLE, failure.reason(), code); assertTrue(failure.retryable(), code);
                for (int i = 0; i < 3; i++) server.takeRequest(Duration.ofSeconds(1));
                assertThrows(IllegalStateException.class, () -> server.takeRequest(Duration.ofMillis(100)), code);
            }
        }
    }
    @Test void nonRetryableOrUnreadableServerErrorsFailOnceAsInvalidResponse() throws Exception {
        var f = fixture();
        Object[][] cases = {
            {502, aiError("INVALID_MODEL_OUTPUT", false)}, {502, aiError("OUTPUT_LIMIT_EXCEEDED", false)},
            // 본문을 읽지 못하거나 code가 없으면 지금처럼 다시 보내지 않는다.
            {500, "<html>Internal Server Error</html>"}, {502, "<html>Bad Gateway</html>"}, {500, ""}, {500, "{}"}, {502, "{\"error\":{}}"},
            // 상태와 code가 계약의 짝이 아니면 재시도하지 않는다.
            {500, aiError("MODEL_PROVIDER_ERROR", true)}, {502, aiError("INTERNAL", true)},
        };
        for (var c : cases) {
            int status = (int) c[0]; String body = (String) c[1];
            try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
                server.enqueue(new ScriptedAiServer.Reply(status, body, Map.of()));
                var failure = assertThrows(AiCallException.class, () -> client(server, TOKEN, Duration.ofSeconds(2))
                        .call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5)));
                assertEquals(AiCallException.Reason.INVALID_RESPONSE, failure.reason(), status + " " + body);
                server.takeRequest(Duration.ofSeconds(1));
                assertThrows(IllegalStateException.class, () -> server.takeRequest(Duration.ofMillis(100)), status + " " + body);
            }
        }
    }
    @Test void oversizedResponseIsBoundedAndNeverRetriedAsTransportFailure() throws Exception {
        try(var server=new ScriptedAiServer(TOKEN,AiHttpClient.REQUEST_LIMIT)) {
            server.enqueue(new ScriptedAiServer.Reply(200," ".repeat(AiHttpClient.RESPONSE_LIMIT+1),Map.of()));
            var error=assertThrows(AiCallException.class,()->client(server,TOKEN,Duration.ofSeconds(2)).call(AiOperation.FACTS,fixture().path("request"),Instant.now().plusSeconds(5)));
            assertEquals(AiCallException.Reason.INVALID_RESPONSE,error.reason());server.takeRequest(Duration.ofSeconds(1));
            assertThrows(IllegalStateException.class,()->server.takeRequest(Duration.ofMillis(100)));
        }
    }
    @Test void authenticationIsNotRetriedAndHasNoRemotePayload() throws Exception {
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
            var failure = assertThrows(AiCallException.class, () -> client(server, "wrong-synthetic-token", Duration.ofSeconds(1))
                    .call(AiOperation.FACTS, fixture().path("request"), Instant.now().plusSeconds(3)));
            assertEquals(AiCallException.Reason.AUTHENTICATION, failure.reason()); assertFalse(failure.getMessage().contains(TOKEN));
        }
    }
    @Test void strictSchemaContextProfileReferenceAndUtf16BoundariesReject() throws Exception {
        var f = fixture(); var request = f.path("request");
        validator.validate(AiOperation.FACTS, request, f.path("response"));
        for (String mutation : new String[]{"context", "profile", "owner", "quote", "unknown", "surrogate", "type"}) {
            ObjectNode response = (ObjectNode) f.path("response").deepCopy();
            ObjectNode evidence = (ObjectNode) response.path("facts").get(0).path("evidence");
            switch (mutation) {
                case "context" -> ((ObjectNode) response.path("context")).put("inputRevision", 999);
                case "profile" -> ((ObjectNode) response.path("meta")).put("profileVersion", "unsupported");
                case "owner" -> evidence.put("noteId", "00000000-0000-4000-8000-000000000099");
                case "quote" -> evidence.put("quote", "invented");
                case "unknown" -> response.put("untrustedExtra", "must not persist");
                case "surrogate" -> { evidence.put("startOffset", 8); evidence.put("endOffset", 9); evidence.put("quote", "🧠"); }
                case "type" -> evidence.put("startOffset", "0");
                default -> fail();
            }
            assertThrows(AiCallException.class, () -> validator.validate(AiOperation.FACTS, request, response), mutation);
        }
    }
    @Test void derivationsRejectForeignFactsDocumentsAndInvalidDependencies() throws Exception {
        JsonNode fixture;
        try (var in=getClass().getResourceAsStream("/ai-contract/derive-normal.json")) { fixture=mapper.readTree(in); }
        validator.validate(AiOperation.DERIVE,fixture.path("request"),fixture.path("response"));
        for(String mutation:new String[]{"scope","note","premise","condition","step","dependency","duplicate"}) {
            ObjectNode response=(ObjectNode)fixture.path("response").deepCopy();
            ObjectNode d=(ObjectNode)response.path("derivations").get(0);
            switch(mutation) {
                case "scope" -> ((ObjectNode)response.path("noveltyScope")).putArray("noteIds").add("00000000-0000-4000-8000-000000000099");
                case "note" -> d.putArray("noteIds").add("00000000-0000-4000-8000-000000000099");
                case "premise" -> d.putArray("premiseFactIds").add("foreign-fact");
                case "condition" -> ((ObjectNode)d.path("conditions").get(0)).put("factId","foreign-fact");
                case "step" -> ((ObjectNode)d.path("steps").get(0)).putArray("factIds").add("foreign-fact");
                case "dependency" -> d.put("dependsOn",d.path("derivationId").asString());
                case "duplicate" -> ((tools.jackson.databind.node.ArrayNode)response.path("derivations")).add(d.deepCopy());
                default -> fail();
            }
            assertThrows(AiCallException.class,()->validator.validate(AiOperation.DERIVE,fixture.path("request"),response),mutation);
        }
    }
    @Test void readinessRequiresEveryProfileAndNeverTrustsHttp200Alone() throws Exception {
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
            server.enqueue(new ScriptedAiServer.Reply(200, "{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[]}", Map.of()));
            assertEquals(AiCallException.Reason.PROFILE, assertThrows(AiCallException.class,
                    () -> client(server, TOKEN, Duration.ofSeconds(1)).ready(Set.of("embeddings-bge-m3-1"))).reason());
        }
    }
    @Test void readinessDoesNotCompeteForTheAnalysisCallPermit() throws Exception {
        var f = fixture();
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT);
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var env = new MockEnvironment(); env.setActiveProfiles("test");
            var single = new AiHttpClient(new AiClientProperties(server.baseUri().toString(), TOKEN, null,
                    Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(5), 1, 1, Duration.ZERO), mapper, schemas, validator, env);
            var held = ScriptedAiServer.Reply.gated(200, f.path("response").toString()); server.enqueue(held);
            var call = executor.submit(() -> single.call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5)));
            server.takeRequest(Duration.ofSeconds(2));
            // 분석 호출이 유일한 자리를 쓰는 동안에도 readiness는 AI에 물을 수 있다.
            server.enqueue(new ScriptedAiServer.Reply(200, "{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"facts-llm-3\"]}", Map.of()));
            single.ready(Set.of("facts-llm-3"));
            // 자리는 여전히 분석 호출 하나로 제한된다. 마감까지 자리가 나지 않으면 UNAVAILABLE이다.
            assertEquals(AiCallException.Reason.UNAVAILABLE, assertThrows(AiCallException.class,
                    () -> single.call(AiOperation.FACTS, f.path("request"), Instant.now().plusMillis(300))).reason());
            held.release(); assertEquals(f.path("response"), call.get(5, java.util.concurrent.TimeUnit.SECONDS).body());
        }
    }
    @Test void callsWaitForAFreeSlotWithinTheirDeadline() throws Exception {
        var f = fixture();
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT);
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var env = new MockEnvironment(); env.setActiveProfiles("test");
            var single = new AiHttpClient(new AiClientProperties(server.baseUri().toString(), TOKEN, null,
                    Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(5), 1, 1, Duration.ZERO), mapper, schemas, validator, env);
            var held = ScriptedAiServer.Reply.gated(200, f.path("response").toString()); server.enqueue(held);
            var first = executor.submit(() -> single.call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5)));
            server.takeRequest(Duration.ofSeconds(2));
            var next = ScriptedAiServer.Reply.gated(200, f.path("response").toString()); next.release(); server.enqueue(next);
            // 한 작업이 동시에 보낸 두 번째 호출은 실패하지 않고 첫 호출이 자리를 내줄 때까지 기다린다.
            var second = executor.submit(() -> single.call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5)));
            Thread.sleep(200); assertFalse(second.isDone());
            held.release();
            assertEquals(f.path("response"), first.get(5, java.util.concurrent.TimeUnit.SECONDS).body());
            assertEquals(f.path("response"), second.get(5, java.util.concurrent.TimeUnit.SECONDS).body());
        }
    }
    private static java.util.function.Supplier<Instant> until(Instant deadline) { return () -> deadline; }
    @Test void backgroundCallsLeaveOneSlotForTheAnalysis() throws Exception {
        var f = fixture();
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT);
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var env = new MockEnvironment(); env.setActiveProfiles("test");
            var two = new AiHttpClient(new AiClientProperties(server.baseUri().toString(), TOKEN, null,
                    Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(5), 1, 2, Duration.ZERO), mapper, schemas, validator, env);
            var held = ScriptedAiServer.Reply.gated(200, f.path("response").toString()); server.enqueue(held);
            var background = executor.submit(() -> two.call(AiOperation.FACTS, f.path("request"), until(Instant.now().plusSeconds(5)), () -> { }, null, true));
            server.takeRequest(Duration.ofSeconds(2));
            // 뒤에서 도는 추천의 몫(2-1=1자리)이 찼다. 추천의 다음 호출은 마감까지 자리를 얻지 못하고 보내지 않는다.
            assertEquals(AiCallException.Reason.UNAVAILABLE, assertThrows(AiCallException.class,
                    () -> two.call(AiOperation.FACTS, f.path("request"), until(Instant.now().plusMillis(300)), () -> { }, null, true)).reason());
            // 일반 분석의 호출은 남은 한 자리로 바로 나간다.
            server.enqueue(new ScriptedAiServer.Reply(200, f.path("response").toString(), Map.of()));
            assertEquals(f.path("response"), two.call(AiOperation.FACTS, f.path("request"), Instant.now().plusSeconds(5)).body());
            held.release(); assertEquals(f.path("response"), background.get(5, java.util.concurrent.TimeUnit.SECONDS).body());
            // 자리가 하나뿐이면 추천도 그 한 자리를 쓴다(최소 1).
            var single = new AiHttpClient(new AiClientProperties(server.baseUri().toString(), TOKEN, null,
                    Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(5), 1, 1, Duration.ZERO), mapper, schemas, validator, env);
            server.enqueue(new ScriptedAiServer.Reply(200, f.path("response").toString(), Map.of()));
            assertEquals(f.path("response"), single.call(AiOperation.FACTS, f.path("request"), until(Instant.now().plusSeconds(5)), () -> { }, null, true).body());
        }
    }
    @Test void deadlineCoversResponseBodyAndMalformedSuccessNeverRetries() throws Exception {
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
            var reply = ScriptedAiServer.Reply.gated(200, "{}"); server.enqueue(reply);
            try {
                assertEquals(AiCallException.Reason.TIMEOUT, assertThrows(AiCallException.class,
                        () -> client(server, TOKEN, Duration.ofMillis(100)).call(AiOperation.FACTS,
                                fixture().path("request"), Instant.now().plusMillis(80))).reason());
            } finally { reply.release(); }
        }
        try (var server = new ScriptedAiServer(TOKEN, AiHttpClient.REQUEST_LIMIT)) {
            server.enqueue(new ScriptedAiServer.Reply(200, "{broken", Map.of()));
            assertEquals(AiCallException.Reason.INVALID_RESPONSE, assertThrows(AiCallException.class,
                    () -> client(server, TOKEN, Duration.ofSeconds(1)).call(AiOperation.FACTS,
                            fixture().path("request"), Instant.now().plusSeconds(2))).reason());
        }
    }
    @Test void cleartextOutsideTestAndMissingPrivateCaAreRejected() {
        var p = new AiClientProperties("http://127.0.0.1:1", TOKEN, null, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 1, Duration.ZERO);
        assertThrows(AiCallException.class, () -> new AiHttpClient(p, mapper, schemas, validator, new MockEnvironment()));
        var tls = new AiClientProperties("https://ai.internal", TOKEN, null, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 1, Duration.ZERO);
        assertThrows(AiCallException.class, () -> new AiHttpClient(tls, mapper, schemas, validator, new MockEnvironment()));
    }
}
