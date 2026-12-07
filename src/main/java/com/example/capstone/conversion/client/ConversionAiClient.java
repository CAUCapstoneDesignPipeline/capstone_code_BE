package com.example.capstone.conversion.client;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiSchemaValidator;
import com.example.capstone.analysis.config.AiClientProperties;
import com.example.capstone.analysis.config.AiFeatureGate;
import com.example.capstone.analysis.config.AiProperties;
import com.example.capstone.conversion.config.HandwritingProperties;

/**
 * 필기 변환의 쪽 호출(AI convertPageImage, POST /internal/v1/conversions/pages) 전용 전송.
 * 주소·토큰·CA와 헤더(Authorization, X-Request-Id, X-Attempt-Id, Idempotency-Key, X-Input-SHA256)는 분석용 AiHttpClient의 관례를 따르되,
 * <ul>
 *   <li>동시 호출 자리를 분석용과 따로 센다(작업 수 × 작업 하나의 쪽 수).</li>
 *   <li>다시 보내기는 이 클래스가 하지 않는다. 다시 보낼지는 쪽마다 호출자가 계약의 오류 표로 정한다. 이 클래스는 한 번 보내고 받은 것을 돌려준다.</li>
 *   <li>X-Attempt-Id는 작업의 시도, Idempotency-Key는 쪽 호출 id다(계약). 같은 쪽을 다시 보낼 때 호출자가 같은 본문 바이트를 넘긴다.</li>
 * </ul>
 * 분석 AI의 스위치(capstone.ai.enabled)가 꺼져 있으면 이 전송도 갖춰지지 않은 것으로 보고, 분석 AI의 운영 차단({@link AiFeatureGate})도 따른다(보수적으로 둔 것. 계약은 주소와 토큰만 요구한다).
 * 본문·응답·토큰은 로그에 남기지 않는다.
 */
@Component
public class ConversionAiClient {
    public static final String PATH="conversions/pages";
    /** 이 operation만 요청 본문 상한이 6MiB다. */
    public static final int REQUEST_LIMIT=6*1024*1024;
    /** 응답 상한. markdown 50,000자(UTF-8로 200KB)와 읽지 못한 곳 200개가 들어가고도 남는다. */
    public static final int RESPONSE_LIMIT=1024*1024;
    private final ObjectMapper mapper;
    private final AiSchemaValidator schemas;
    private final HttpClient http;
    private final URI endpoint;
    private final String token;
    private final Semaphore permits;
    private final AiFeatureGate gate;

    public ConversionAiClient(AiProperties flags,AiClientProperties config,HandwritingProperties handwriting,ObjectMapper mapper,AiSchemaValidator schemas,Environment environment,AiFeatureGate gate) {
        this.mapper=mapper;this.gate=gate;this.schemas=schemas;permits=new Semaphore(handwriting.pageConcurrency()*handwriting.jobConcurrency());
        HttpClient client=null;URI uri=null;
        try { if(flags.enabled() && config.valid() && config.baseUrl()!=null && !config.baseUrl().isBlank()) { uri=base(config,environment);client=client(config,uri); } }
        catch(AiCallException invalid) { client=null;uri=null; }
        http=client;endpoint=uri==null?null:uri.resolve(PATH);token=client==null?null:config.serviceToken();
    }

    /** AiHttpClient와 같은 검사: https(시험 프로필의 loopback만 http), 경로·질의·사용자 정보 없음, 16자 이상의 출력 가능한 토큰. */
    private static URI base(AiClientProperties config,Environment environment) {
        URI uri;
        try { uri=URI.create(config.baseUrl()); } catch(RuntimeException invalid) { throw configuration(); }
        boolean test=environment.matchesProfiles("test") && !environment.matchesProfiles("prod");
        boolean loopback=test && "http".equals(uri.getScheme()) && Set.of("127.0.0.1","localhost").contains(uri.getHost());
        if((!"https".equals(uri.getScheme()) && !loopback) || uri.getHost()==null || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null
                || !Set.of("","/").contains(uri.getPath()) || config.serviceToken()==null || config.serviceToken().length()<16
                || config.serviceToken().chars().anyMatch(c->c<33 || c>126))throw configuration();
        return URI.create(uri.toString().replaceAll("/$","")+"/internal/v1/");
    }
    private static HttpClient client(AiClientProperties config,URI base) {
        var builder=HttpClient.newBuilder().connectTimeout(config.connectTimeout()).followRedirects(HttpClient.Redirect.NEVER);
        if("https".equals(base.getScheme())) {
            if(config.caCertificate()==null || config.caCertificate().isBlank())throw configuration();
            try(var input=Files.newInputStream(Path.of(config.caCertificate()))) {
                var certificates=CertificateFactory.getInstance("X.509").generateCertificates(input);if(certificates.isEmpty())throw configuration();
                var trust=KeyStore.getInstance(KeyStore.getDefaultType());trust.load(null);int i=0;
                for(var certificate:certificates)trust.setCertificateEntry("ca-"+i++,certificate);
                var factory=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());factory.init(trust);
                var ssl=SSLContext.getInstance("TLS");ssl.init(null,factory.getTrustManagers(),null);builder.sslContext(ssl);
            } catch(AiCallException invalid) { throw invalid; } catch(Exception invalid) { throw configuration(); }
        }
        return builder.build();
    }

    /** AI 서버 호출 설정(주소·서비스 토큰, 분석 AI 스위치)이 갖춰졌는가. 설정만 보고 네트워크를 쓰지 않는다. */
    public boolean configured() { return http!=null; }
    /**
     * 분석 AI의 운영 차단(AiFeatureGate: 운영의 release 승인, 중지 파일)이 지금 AI 호출을 허락하는가. 필기 접수와 쪽을 보내기 직전마다 본다.
     * 차단으로 바뀌는 순간 분석 쪽 fence도 끄는 것은 분석 호출이 이 문을 볼 때와 같다.
     */
    public boolean permitted() { return http!=null && gate.allowed(); }

    /** 쪽 하나의 요청 본문. 쪽 이미지와 쪽 번호, BE가 발급한 추적용 id만 싣는다. 스키마(conversion-schemas.json)에 맞지 않으면 보내지 않는다. */
    public byte[] body(UUID traceId,UUID attemptId,UUID pageCallId,int page,String mediaType,byte[] image) {
        var payload=mapper.createObjectNode();
        payload.putObject("context").put("jobId",traceId.toString()).put("attemptId",attemptId.toString()).put("pageCallId",pageCallId.toString()).put("page",page);
        payload.put("route","handwriting");
        payload.putObject("image").put("mediaType",mediaType).put("data",java.util.Base64.getEncoder().encodeToString(image));
        schemas.validate("ConversionPageRequest",payload);
        byte[] body=mapper.writeValueAsBytes(payload);
        if(body.length>REQUEST_LIMIT)throw new AiCallException(AiCallException.Reason.INPUT_LIMIT);
        return body;
    }

    /** 200 응답 본문이 계약 스키마(ConversionPageResponse)에 맞는가. */
    public boolean validResponse(JsonNode json) {
        try { schemas.validate("ConversionPageResponse",json);return true; } catch(AiCallException invalid) { return false; }
    }

    /** 받은 답. status는 HTTP 상태이고 200이면 json이 있다(스키마 검사 전). 아니면 errorCode에 오류 본문의 code가 있을 수 있다. */
    public record Reply(int status,JsonNode json,String errorCode,long retryAfterSeconds) {
        @Override public String toString() { return "ConversionReply[status="+status+", errorCode="+errorCode+"]"; }
    }
    /** 시간 안에 답을 받지 못함. */
    public static final class Timeout extends Exception { public Timeout() { super("Conversion page call timed out",null,false,false); } }
    /** 연결 실패 등 답이 없음. */
    public static final class Unreachable extends Exception { public Unreachable() { super("Conversion page call failed",null,false,false); } }

    /**
     * 한 번 보낸다. 자리(동시 호출 수)가 빌 때까지 timeout 안에서 기다린다. 200의 본문이 JSON이 아니거나 상한을 넘으면 status 200에 json이 null이다.
     */
    public Reply send(byte[] body,UUID attemptId,UUID pageCallId,Duration timeout) throws Timeout,Unreachable,InterruptedException {
        if(!configured())throw new Unreachable();
        long started=System.nanoTime();
        if(!permits.tryAcquire(Math.max(1,timeout.toMillis()),TimeUnit.MILLISECONDS))throw new Unreachable();
        CompletableFuture<HttpResponse<byte[]>> future=null;
        try {
            Duration left=timeout.minusNanos(System.nanoTime()-started);if(left.isNegative() || left.isZero())throw new Timeout();
            var request=HttpRequest.newBuilder(endpoint).timeout(left).header("Authorization","Bearer "+token).header("X-Request-Id",UUID.randomUUID().toString())
                    .header("X-Attempt-Id",attemptId.toString()).header("Idempotency-Key",pageCallId.toString()).header("Accept","application/json")
                    .header("Content-Type","application/json").header("X-Input-SHA256",sha256(body)).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            future=http.sendAsync(request,ignored->new BoundedBody(RESPONSE_LIMIT));
            HttpResponse<byte[]> response;
            try { response=future.get(Math.max(1,left.toMillis()),TimeUnit.MILLISECONDS); }
            catch(TimeoutException late) { throw new Timeout(); }
            catch(ExecutionException failed) {
                for(Throwable cause=failed.getCause();cause!=null;cause=cause.getCause()) {
                    if(cause instanceof java.net.http.HttpTimeoutException)throw new Timeout();
                    if(cause instanceof Oversize)return new Reply(200,null,null,0);
                }
                throw new Unreachable();
            }
            int status=response.statusCode();long retry=0;
            try { retry=Long.parseLong(response.headers().firstValue("Retry-After").orElse("0").strip()); } catch(NumberFormatException ignored) { retry=0; }
            if(status==200) {
                if(!response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT).startsWith("application/json"))return new Reply(200,null,null,0);
                try { return new Reply(200,mapper.readTree(response.body()),null,0); } catch(RuntimeException malformed) { return new Reply(200,null,null,0); }
            }
            String code=null;
            try { var n=mapper.readTree(response.body()).path("error").path("code");if(n.isString() && n.asString().matches("[A-Z_]{1,60}"))code=n.asString(); } catch(RuntimeException ignored) { code=null; }
            return new Reply(status,null,code,Math.max(0,retry));
        } finally {
            if(future!=null && !future.isDone())future.cancel(true);
            permits.release();
        }
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
    private static AiCallException configuration() { return new AiCallException(AiCallException.Reason.CONFIGURATION); }
    private static final class Oversize extends RuntimeException { Oversize() { super("Response too large",null,false,false); } }
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream body=new ByteArrayOutputStream();
        private final int max;
        private Flow.Subscription subscription;
        BoundedBody(int max) { this.max=max; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) { this.subscription=subscription;subscription.request(1); }
        @Override public void onNext(List<ByteBuffer> items) {
            for(var item:items) {
                if(body.size()+item.remaining()>max) { subscription.cancel();result.completeExceptionally(new Oversize());return; }
                byte[] bytes=new byte[item.remaining()];item.get(bytes);body.writeBytes(bytes);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public void onComplete() { result.complete(body.toByteArray()); }
    }
}
