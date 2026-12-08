package com.example.capstone.reminder;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI 서버의 POST /internal/v1/reminder/sense-decisions(decideReminderSenses)를 흉내 내는 처리기. 합성 AI 서버(SyntheticPipelineServer.handlers)에 붙여
 * 분석과 같은 주소로 받는다. 받은 요청(헤더·본문 바이트)을 모두 남기고, 시험이 정한 답(handler)을 돌려준다. 답의 모양은 계약 ai-openapi.yaml의 예시와 AI 5f46833의
 * app/api/v1/reminder.py를 따른다. 확률은 키워드 표기마다 정할 수 있고 정하지 않으면 0.9·0.8이다.
 */
final class FakeReminderSense implements HttpHandler {
    static final String PATH = "/reminder/sense-decisions";
    private static final ObjectMapper mapper = new ObjectMapper();

    record Received(Map<String, String> headers, byte[] body, JsonNode json) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        List<String> keywords() {
            return json.path("pairs").valueStream().map(p -> p.path("keyword").asString()).toList();
        }
    }

    record Reply(int status, String body, Map<String, String> headers, long delayMillis) {
        static Reply json(int status, String body) {
            return new Reply(status, body, Map.of(), 0);
        }

        static Reply error(int status, String code) {
            return json(status, "{\"error\":{\"code\":\"" + code + "\",\"message\":\"x\",\"retryable\":false,\"requestId\":\"00000000-0000-4000-8000-000000000000\"}}");
        }
    }

    final List<Received> received = new CopyOnWriteArrayList<>();
    /** 키워드 표기 → {sense, explains}. */
    final Map<String, double[]> probabilities = new ConcurrentHashMap<>();
    volatile Function<Received, Reply> handler = this::normal;
    /** 받은 뒤 답하기 전에 entered를 내리고 release를 기다린다(둘 다 비어 있지 않을 때). */
    volatile CountDownLatch entered = new CountDownLatch(0);
    volatile CountDownLatch release = new CountDownLatch(0);

    void reset() {
        received.clear();
        probabilities.clear();
        handler = this::normal;
        entered = new CountDownLatch(0);
        release = new CountDownLatch(0);
    }

    /** 정상 답: context 그대로, 쌍마다 같은 순서로 두 확률, meta, usage. */
    ObjectNode response(Received request) {
        ObjectNode out = mapper.createObjectNode();
        out.set("context", request.json().path("context"));
        ObjectNode meta = out.putObject("meta");
        meta.put("profileVersion", "reminder-sense-decisions-1").put("provider", "fixture").put("model", "reminder-sense-model")
                .put("modelRevision", "fixture-revision-1").put("promptVersion", "reminder-sense-1").put("schemaVersion", "1.0")
                .put("preprocessingVersion", "reminder-sense-input-1").put("durationMs", 3);
        ArrayNode decisions = out.putArray("decisions");
        for (JsonNode pair : request.json().path("pairs")) {
            double[] p = probabilities.getOrDefault(pair.path("keyword").asString(), new double[] {0.9, 0.8});
            decisions.addObject().put("pairId", pair.path("pairId").asString()).put("sense", p[0]).put("explains", p[1]);
        }
        out.putObject("usage").put("inputTokens", 100 * request.json().path("pairs").size()).put("outputTokens", 0);
        return out;
    }

    Reply normal(Received request) {
        return Reply.json(200, response(request).toString());
    }

    @Override
    public void handle(HttpExchange exchange) {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            var headers = new java.util.HashMap<String, String>();
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.getFirst()));
            JsonNode json;
            try {
                json = mapper.readTree(body);
            } catch (RuntimeException e) {
                json = mapper.createObjectNode();
            }
            var request = new Received(Map.copyOf(headers), body, json);
            received.add(request);
            entered.countDown();
            release.await(30, TimeUnit.SECONDS);
            Reply reply = handler.apply(request);
            if (reply.delayMillis() > 0) {
                Thread.sleep(reply.delayMillis());
            }
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            reply.headers().forEach((k, v) -> exchange.getResponseHeaders().set(k, v));
            exchange.sendResponseHeaders(reply.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                exchange.getResponseBody().write(out);
            }
        } catch (Exception ignored) {
            // 끊긴 요청
        }
    }
}
