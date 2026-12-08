package com.example.capstone.conversion;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI 서버의 POST /internal/v1/conversions/pages를 흉내 내는 가짜 서버(loopback, 임의 포트). 받은 요청(헤더·본문)을 모두 남기고,
 * 시험이 정한 답(handler)을 돌려준다. 답의 모양은 AI 573bf64의 app/api/v1/conversion.py와 계약 사본 ai-conversion-pages.json을 따른다.
 */
public final class FakeConversionAi implements AutoCloseable {
    public static final String TOKEN="synthetic-service-token-0001";
    public static final String ENGINE="handwriting:synthetic-model:medium:handwriting-2";
    private static final ObjectMapper mapper=new ObjectMapper();

    public record Received(Map<String,String> headers,byte[] body,JsonNode json) {
        public int page() { return json.path("context").path("page").asInt(); }
        public String header(String name) { return headers.get(name.toLowerCase(java.util.Locale.ROOT)); }
    }
    public record Reply(int status,String body,Map<String,String> headers,long delayMillis) {
        public static Reply json(int status,String body) { return new Reply(status,body,Map.of(),0); }
    }

    private final HttpServer server;
    public final List<Received> received=new CopyOnWriteArrayList<>();
    public volatile Function<Received,Reply> handler=FakeConversionAi::normal;

    public FakeConversionAi() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/internal/v1/conversions/pages",exchange->{
            try(exchange) {
                byte[] body=exchange.getRequestBody().readAllBytes();
                var headers=new java.util.HashMap<String,String>();
                exchange.getRequestHeaders().forEach((k,v)->headers.put(k.toLowerCase(java.util.Locale.ROOT),v.getFirst()));
                JsonNode json;
                try { json=mapper.readTree(body); } catch(RuntimeException e) { json=mapper.createObjectNode(); }
                var request=new Received(Map.copyOf(headers),body,json);received.add(request);
                Reply reply=handler.apply(request);
                if(reply.delayMillis()>0)try { Thread.sleep(reply.delayMillis()); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
                byte[] out=reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                reply.headers().forEach((k,v)->exchange.getResponseHeaders().set(k,v));
                exchange.sendResponseHeaders(reply.status(),out.length==0?-1:out.length);
                if(out.length>0)exchange.getResponseBody().write(out);
            } catch(Exception ignored) { /* 연결이 끊긴 요청 */ }
        });
        server.start();
    }

    public URI uri() { return URI.create("http://127.0.0.1:"+server.getAddress().getPort()); }
    @Override public void close() { server.stop(0); }
    public void reset() { received.clear();handler=FakeConversionAi::normal; }

    /** 정상 답. markdown은 쪽 번호가 든 지어낸 글과 [읽지 못함] 하나다. */
    public static Reply normal(Received request) { return ok(request,"# 쪽 "+request.page()+"\n\n큐는 FIFO 순서를 따른다. [읽지 못함]",true,"google"); }

    public static Reply ok(Received request,String markdown,boolean usage,String provider) { return Reply.json(200,answer(request,markdown,usage,provider).toString()); }

    public static ObjectNode answer(Received request,String markdown,boolean usage,String provider) {
        var out=mapper.createObjectNode();
        out.set("context",request.json().path("context"));
        out.put("route","handwriting");
        out.putObject("meta").put("profileVersion","conversion-handwriting-llm-1").put("provider",provider).put("model","synthetic-model").put("modelRevision","synthetic-model@1")
                .put("promptVersion","handwriting-2").put("schemaVersion","1.0").put("preprocessingVersion","page-image-1").put("durationMs",10);
        out.put("engineRevision",ENGINE);
        out.put("markdown",markdown);
        var unreadable=out.putArray("unreadable");
        if(markdown.contains("[읽지 못함]"))unreadable.addObject().put("reason","흐림").put("hint","오른쪽 여백 "+request.page()+"쪽");
        if(usage)out.putObject("usage").put("inputTokens",1000+request.page()).put("outputTokens",200);
        return out;
    }

    public static Reply error(int status,String code) {
        return Reply.json(status,"{\"error\":{\"code\":\""+code+"\",\"message\":\"x\",\"requestId\":\"00000000-0000-4000-8000-000000000000\",\"retryable\":false}}");
    }
    public static Reply error(int status,String code,long retryAfter) {
        return new Reply(status,"{\"error\":{\"code\":\""+code+"\",\"message\":\"x\",\"requestId\":\"00000000-0000-4000-8000-000000000000\",\"retryable\":true}}",Map.of("Retry-After",Long.toString(retryAfter)),0);
    }
}
