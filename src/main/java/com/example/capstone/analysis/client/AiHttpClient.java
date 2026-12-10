package com.example.capstone.analysis.client;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.config.AiClientProperties;

/** The sole transport retry layer. Every attempt reuses serialized bytes and the logical stage ID. */
@Component
public final class AiHttpClient {
    public static final int REQUEST_LIMIT = 2 * 1024 * 1024;
    public static final int RESPONSE_LIMIT = 4 * 1024 * 1024;
    private final AiClientProperties config;
    private final ObjectMapper mapper;
    private final AiSchemaValidator schemas;
    private final AiResponseValidator validator;
    private final HttpClient http;
    private final URI base;
    private final Semaphore permits;
    /** 뒤에서 도는 비슷한 개념 추천의 호출이 쓰는 자리. 전체 자리에서 하나를 빼(최소 1) 일반 분석에 한 자리가 늘 남는다. */
    private final Semaphore background;
    @org.springframework.beans.factory.annotation.Autowired
    public AiHttpClient(com.example.capstone.analysis.config.AiProperties flags,AiClientProperties config,ObjectMapper mapper,
            AiSchemaValidator schemas,AiResponseValidator validator,Environment environment) {
        this(flags.enabled()?config:new AiClientProperties(null,null,null,config.connectTimeout(),config.callTimeout(),config.embeddingTimeout(),config.maxAttempts(),config.maxConcurrent(),config.retryBase()),
                mapper,schemas,validator,environment,false);
    }
    public AiHttpClient(AiClientProperties config, ObjectMapper mapper, AiSchemaValidator schemas,
            AiResponseValidator validator, Environment environment) { this(config,mapper,schemas,validator,environment,true); }
    private AiHttpClient(AiClientProperties config,ObjectMapper mapper,AiSchemaValidator schemas,AiResponseValidator validator,Environment environment,boolean strict) {
        this.config=config;this.mapper=mapper;this.schemas=schemas;this.validator=validator;permits=new Semaphore(config.valid()?config.maxConcurrent():1);
        background=new Semaphore(Math.max(1,(config.valid()?config.maxConcurrent():1)-1));
        Transport transport=null;
        try { if(!config.valid())throw configuration();if(config.baseUrl()!=null && !config.baseUrl().isBlank())transport=transport(config,environment); }
        catch(AiCallException invalid) { if(strict)throw invalid; }
        base=transport==null?null:transport.base();http=transport==null?null:transport.client();
    }
    private Transport transport(AiClientProperties config,Environment environment) {
        URI uri;
        try { uri = URI.create(config.baseUrl()); } catch (RuntimeException invalid) { throw configuration(); }
        boolean test = environment.matchesProfiles("test") && !environment.matchesProfiles("prod");
        boolean loopback = test && "http".equals(uri.getScheme()) && Set.of("127.0.0.1", "localhost").contains(uri.getHost());
        if ((!"https".equals(uri.getScheme()) && !loopback) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null || !Set.of("", "/").contains(uri.getPath())
                || config.serviceToken() == null || config.serviceToken().length() < 16
                || config.serviceToken().chars().anyMatch(c -> c < 33 || c > 126)) throw configuration();
        URI base = URI.create(uri.toString().replaceAll("/$", "") + "/internal/v1/");
        var builder = HttpClient.newBuilder().connectTimeout(config.connectTimeout()).followRedirects(HttpClient.Redirect.NEVER);
        if ("https".equals(uri.getScheme())) {
            if (config.caCertificate() == null || config.caCertificate().isBlank()) throw configuration();
            try (var input = Files.newInputStream(Path.of(config.caCertificate()))) {
                var certificates = CertificateFactory.getInstance("X.509").generateCertificates(input);
                if (certificates.isEmpty()) throw configuration();
                var trust = KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null);
                int i = 0; for (var certificate : certificates) trust.setCertificateEntry("ca-" + i++, certificate);
                var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); factory.init(trust);
                var ssl = SSLContext.getInstance("TLS"); ssl.init(null, factory.getTrustManagers(), null); builder.sslContext(ssl);
            } catch (Exception invalid) { throw configuration(); }
        }
        return new Transport(base,builder.build());
    }
    private record Transport(URI base,HttpClient client) { }
    public boolean configured() { return http != null; }
    /** readiness는 분석 호출의 동시 실행 자리를 쓰지 않는다. 호출 빈도는 AiActivationService의 짧은 캐시가 줄인다. */
    public void ready(Set<String> requiredProfiles) {
        Instant until = Instant.now().plusSeconds(3);
        var response = exchange("health/ready", null, UUID.randomUUID().toString(), Duration.ofSeconds(3), () -> until, () -> { }, null, false, false, config.maxAttempts());
        schemas.validate("Readiness", response.body());
        Set<String> actual = new HashSet<>(); response.body().path("profileVersions").forEach(n -> actual.add(n.asString()));
        if (!actual.containsAll(requiredProfiles)) throw new AiCallException(AiCallException.Reason.PROFILE);
    }
    public CallResult call(AiOperation operation, JsonNode payload, Instant deadline) {
        return call(operation,payload,deadline,()->{ });
    }
    public CallResult call(AiOperation operation, JsonNode payload, Instant deadline, Runnable reserveAttempt) {
        return call(operation,payload,deadline,reserveAttempt,null);
    }
    /**
     * beforeWait가 있으면 429·503 뒤 Retry-After(또는 backoff)만큼 기다리기 전과 기다리는 동안 1초마다 부른다. 던지면 기다리지 않고 그 예외로 끝난다
     * (비슷한 개념 추천이 흐름 마감과 실행의 lease를 보는 자리). 기다림이 deadline을 넘으면 기다리지 않고 TIMEOUT이다. null이면 지금까지와 같다.
     */
    public CallResult call(AiOperation operation, JsonNode payload, Instant deadline, Runnable reserveAttempt, Runnable beforeWait) {
        return call(operation,payload,()->deadline,reserveAttempt,beforeWait,false);
    }
    /**
     * background가 true면 뒤에서 도는 비슷한 개념 추천의 호출이다. 전체 자리(maxConcurrent)를 쓰기 전에 그 흐름 몫의 자리(maxConcurrent-1, 최소 1)를 먼저 얻으므로
     * 추천이 아무리 많이 보내도 일반 분석이 쓸 자리가 하나 남는다. 두 자리 모두 마감 안에서 기다리고, 얻지 못하면 UNAVAILABLE이다.
     * deadline은 볼 때마다 다시 읽는다(추천은 재전송 앞에서 일반 분석을 기다린 만큼 마감을 늦춘다).
     */
    public CallResult call(AiOperation operation, JsonNode payload, java.util.function.Supplier<Instant> deadline, Runnable reserveAttempt, Runnable beforeWait, boolean background) {
        schemas.validate(operation.requestSchema(), payload);
        validator.validateRequest(payload);
        byte[] body = mapper.writeValueAsBytes(payload);
        if (body.length > REQUEST_LIMIT) throw new AiCallException(AiCallException.Reason.INPUT_LIMIT);
        String requestId = payload.path("context").path("stageExecutionId").asString();
        try { UUID.fromString(requestId); } catch (RuntimeException invalid) { throw new AiCallException(AiCallException.Reason.INVALID_RESPONSE); }
        // JDK HTTP has one whole-response future. Enforce the read ceiling conservatively
        // from dispatch, so connect/header/body together cannot exceed 125s (embedding 35s).
        Duration callLimit=operation == AiOperation.EMBEDDINGS ? config.embeddingTimeout() : config.callTimeout();
        Duration readCeiling=Duration.ofSeconds(operation == AiOperation.EMBEDDINGS ? 35 : 125);
        // 연결형 카드 만들기는 호출마다 사용자의 하루 한도를 쓰므로 HTTP 재전송을 하지 않는다(실패하면 흐름이 다음 쌍으로 넘어가거나 멈춘다).
        int attempts = operation == AiOperation.LINK_CARDS ? 1 : config.maxAttempts();
        var result = exchange(operation.path(), body, requestId,
                callLimit.compareTo(readCeiling)<0?callLimit:readCeiling, deadline,reserveAttempt,beforeWait,true,background,attempts);
        validator.validate(operation, payload, result.body());
        return result;
    }
    private CallResult exchange(String path, byte[] body, String requestId, Duration timeout, java.util.function.Supplier<Instant> deadline,Runnable reserveAttempt,Runnable beforeWait,boolean limited,boolean behind,int maxAttempts) {
        if (!configured()) throw configuration();
        // 한 작업이 여러 호출을 동시에 보내므로 자리가 빌 때까지 마감 안에서 기다린다. 마감까지 자리가 없으면 UNAVAILABLE이다.
        // 뒤에서 도는 추천은 자기 몫의 자리를 먼저 얻고 전체 자리를 얻는다(얻는 순서가 늘 같아 서로 막히지 않는다).
        if (limited && behind) acquire(background, deadline.get());
        if (limited) {
            try { acquire(permits, deadline.get()); } catch (AiCallException unavailable) { if (behind) background.release(); throw unavailable; }
        }
        long started = System.nanoTime();
        try {
            AiCallException last = new AiCallException(AiCallException.Reason.UNAVAILABLE);
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                Duration remaining = Duration.between(Instant.now(), deadline.get());
                if (remaining.isNegative() || remaining.isZero()) throw new AiCallException(AiCallException.Reason.TIMEOUT);
                Duration limit = remaining.compareTo(timeout) < 0 ? remaining : timeout;
                var request = HttpRequest.newBuilder(base.resolve(path)).timeout(limit)
                        .header("Authorization", "Bearer " + config.serviceToken()).header("X-Request-Id", requestId)
                        .header("X-Attempt-Id", UUID.randomUUID().toString()).header("Idempotency-Key", requestId)
                        .header("Accept", "application/json");
                if (body == null) request.GET();
                else request.header("Content-Type", "application/json").header("X-Input-SHA256", hashBytes(body))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
                long delay = Math.min(4000, config.retryBase().toMillis() * (1L << (attempt - 1)));
                reserveAttempt.run();
                CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(request.build(), ignored -> new BoundedBody(RESPONSE_LIMIT));
                try {
                    var response = future.get(Math.max(1, limit.toMillis()), TimeUnit.MILLISECONDS);
                    int status = response.statusCode();
                    if (status == 200) {
                        if (!response.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
                            throw new AiCallException(AiCallException.Reason.INVALID_RESPONSE);
                        }
                        try { return new CallResult(mapper.readTree(response.body()), attempt, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)); }
                        catch (RuntimeException malformed) { throw new AiCallException(AiCallException.Reason.INVALID_RESPONSE); }
                    }
                    if (status == 401 || status == 403) throw new AiCallException(AiCallException.Reason.AUTHENTICATION);
                    if(status==422) {
                        try { if("UNSUPPORTED_PROFILE".equals(mapper.readTree(response.body()).path("error").path("code").asString())) throw new AiCallException(AiCallException.Reason.PROFILE); }
                        catch(AiCallException profile) { throw profile; }catch(RuntimeException invalid) { throw new AiCallException(AiCallException.Reason.INVALID_RESPONSE); }
                    }
                    // 503 WEB_SEARCH_UNAVAILABLE(연결형 카드 만들기의 웹 검색이 꺼짐)은 재시도해도 같으므로 다시 보내지 않고 설정 문제로 끝낸다.
                    if(status==503) {
                        try { if("WEB_SEARCH_UNAVAILABLE".equals(mapper.readTree(response.body()).path("error").path("code").asString())) throw new AiCallException(AiCallException.Reason.CONFIGURATION); }
                        catch(AiCallException configuration) { throw configuration; } catch(RuntimeException unreadable) { /* 본문을 읽지 못한 503은 지금처럼 다시 보낸다. */ }
                    }
                    // 504는 AI의 MODEL_TIMEOUT(재시도 가능)이다. 응답이 틀린 것이 아니라 시간이 모자란 것이라 503처럼 다시 보낸다.
                    // 500 INTERNAL과 502 MODEL_PROVIDER_ERROR는 AI가 재시도 가능으로 표시한 일시 오류라 503처럼 다시 보낸다.
                    // 502 INVALID_MODEL_OUTPUT·OUTPUT_LIMIT_EXCEEDED, 본문을 읽지 못하거나 code가 없는 500·502는 지금처럼 다시 보내지 않는다.
                    if (status != 429 && status != 503 && status != 504 && !transientServerError(status, response.body()))
                        throw new AiCallException(AiCallException.Reason.INVALID_RESPONSE);
                    last = new AiCallException(status == 504 ? AiCallException.Reason.TIMEOUT : AiCallException.Reason.UNAVAILABLE);
                    try {
                        long retry = Long.parseLong(response.headers().firstValue("Retry-After").orElse("0"));
                        if (retry >= 1 && retry <= 60) delay = retry * 1000;
                    } catch (NumberFormatException ignored) { /* Use bounded local backoff. */ }
                } catch (java.util.concurrent.TimeoutException timeoutException) {
                    future.cancel(true); last = new AiCallException(AiCallException.Reason.TIMEOUT);
                } catch (java.util.concurrent.ExecutionException failed) {
                    future.cancel(true);
                    Throwable cause = failed.getCause();
                    for(int depth=0;cause!=null && depth<16;depth++,cause=cause.getCause()) {
                        if(cause instanceof AiCallException bounded) throw bounded;
                        if(cause instanceof javax.net.ssl.SSLException) throw new AiCallException(AiCallException.Reason.AUTHENTICATION);
                    }
                    last = new AiCallException(AiCallException.Reason.UNAVAILABLE);
                } catch (InterruptedException interrupted) {
                    future.cancel(true); Thread.currentThread().interrupt(); throw new AiCallException(AiCallException.Reason.UNAVAILABLE);
                }
                if (attempt == maxAttempts) throw last;
                delay += delay == 0 ? 0 : ThreadLocalRandom.current().nextLong(Math.min(250, delay) + 1);
                if (beforeWait != null) beforeWait.run();
                if (!Instant.now().plusMillis(delay).isBefore(deadline.get())) throw new AiCallException(AiCallException.Reason.TIMEOUT);
                try {
                    if (beforeWait == null) Thread.sleep(delay);
                    else for (long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay), left; (left = end - System.nanoTime()) > 0; ) {
                        Thread.sleep(Math.max(1, Math.min(1000, TimeUnit.NANOSECONDS.toMillis(left))));
                        if (end - System.nanoTime() > 0) beforeWait.run();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); throw new AiCallException(AiCallException.Reason.UNAVAILABLE);
                }
            }
            throw last;
        } finally { if (limited) permits.release(); if (limited && behind) background.release(); }
    }
    /** AI 오류 계약(api/ai-api.md)에서 재시도 가능인 500 INTERNAL·502 MODEL_PROVIDER_ERROR인지. 상태와 code가 계약의 짝일 때만 참이다. */
    private boolean transientServerError(int status, byte[] body) {
        if (status != 500 && status != 502) return false;
        String code;
        try { code = mapper.readTree(body).path("error").path("code").asString(); }
        catch (RuntimeException unreadable) { return false; }
        return (status == 500 && "INTERNAL".equals(code)) || (status == 502 && "MODEL_PROVIDER_ERROR".equals(code));
    }
    private static void acquire(Semaphore seats, Instant deadline) {
        long wait = Math.max(0, Duration.between(Instant.now(), deadline).toMillis());
        try { if (!seats.tryAcquire(wait, TimeUnit.MILLISECONDS)) throw new AiCallException(AiCallException.Reason.UNAVAILABLE); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AiCallException(AiCallException.Reason.UNAVAILABLE); }
    }
    /**
     * 챗봇 SSE를 연다. 되돌릴 수 없는 스트림이라 재시도하지 않고 X-Attempt-Id·Idempotency-Key를 보내지 않는다.
     * 응답 헤더까지만 callTimeout을 적용하고, 본문은 호출자가 닫을 때까지 읽는다. 분석 호출의 동시 실행 자리는 쓰지 않는다.
     */
    public ChatResponse chat(JsonNode payload) {
        if (!configured()) throw configuration();
        byte[] body = mapper.writeValueAsBytes(payload);
        if (body.length > REQUEST_LIMIT) throw new AiCallException(AiCallException.Reason.INPUT_LIMIT);
        var request = HttpRequest.newBuilder(base.resolve("chat")).timeout(config.callTimeout())
                .header("Authorization", "Bearer " + config.serviceToken()).header("X-Request-Id", UUID.randomUUID().toString())
                .header("Accept", "text/event-stream").header("Content-Type", "application/json").header("X-Input-SHA256", hashBytes(body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        try {
            HttpResponse<java.io.InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            String type = response.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT);
            if (response.statusCode() == 200 && type.startsWith("text/event-stream")) return new ChatResponse(200, null, response.body());
            String code = null;
            try (var in = response.body()) {
                JsonNode error = mapper.readTree(in.readNBytes(65536)).path("error").path("code");
                if (error.isString()) code = error.asString();
            } catch (RuntimeException | java.io.IOException ignored) { /* 오류 본문은 코드만 쓴다. */ }
            return new ChatResponse(response.statusCode() == 200 ? 502 : response.statusCode(), code, null);
        } catch (java.net.http.HttpTimeoutException timeout) { throw new AiCallException(AiCallException.Reason.TIMEOUT);
        } catch (java.io.IOException failed) { throw new AiCallException(AiCallException.Reason.UNAVAILABLE);
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AiCallException(AiCallException.Reason.UNAVAILABLE); }
    }
    /** status가 200이면 body는 SSE 스트림이고, 아니면 errorCode에 AI 계약 오류 코드가 있다. */
    public record ChatResponse(int status, String errorCode, java.io.InputStream body) {
        @Override public String toString() { return "AiChatResponse[status=" + status + ", errorCode=" + errorCode + "]"; }
    }
    private static String hashBytes(byte[] bytes) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
    private static AiCallException configuration() { return new AiCallException(AiCallException.Reason.CONFIGURATION); }
    public record CallResult(JsonNode body, int attempts, long durationMs) {
        @Override public String toString() { return "AiCallResult[attempts=" + attempts + ", durationMs=" + durationMs + ", body=<redacted>]"; }
    }
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final int max;
        private Flow.Subscription subscription;
        BoundedBody(int max) { this.max = max; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) { this.subscription = subscription; subscription.request(1); }
        @Override public void onNext(List<ByteBuffer> items) {
            for (var item : items) {
                if (body.size() + item.remaining() > max) {
                    subscription.cancel(); result.completeExceptionally(new AiCallException(AiCallException.Reason.INVALID_RESPONSE)); return;
                }
                byte[] bytes = new byte[item.remaining()]; item.get(bytes); body.writeBytes(bytes);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public void onComplete() { result.complete(body.toByteArray()); }
    }
}
