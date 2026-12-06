package com.example.capstone.conversion.worker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.conversion.client.ConversionAiClient;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.config.HandwritingProperties;
import com.example.capstone.conversion.service.ConversionService;
import com.example.capstone.conversion.service.HandwritingConversionService;
import com.example.capstone.conversion.service.HandwritingConversionService.Attempt;
import com.example.capstone.conversion.service.SourceStorage;
import com.example.capstone.conversion.worker.HandwritingPages.Page;
import com.example.capstone.conversion.worker.HandwritingPages.Unknown;

/**
 * 필기 변환 작업의 실행 자리(#238, docs #73). 글자 층 변환의 {@link ConversionWorker}와 다른 자리이고 필기 작업만 꺼낸다.
 * <ul>
 *   <li>변환 worker가 켜져 있고(CAPSTONE_CONVERSION_WORKER_ENABLED) 필기 변환이 갖춰진 서버에서만 일한다. 아니면 DB도 보지 않는다.</li>
 *   <li>동시에 도는 작업은 handwriting.job-concurrency개, 작업 하나가 동시에 보내는 쪽은 handwriting.page-concurrency개다.</li>
 *   <li>쪽마다: 따로 띄운 프로세스에서 그리고({@link PageRenderer}) → 지출을 올리고 → AI 서버로 보낸다. 쪽이 끝날 때마다 finished_pages를 올리고,
 *       쪽 사이마다 임대를 늘리며 취소되었는지 본다(취소되었으면 결과를 쓰지 않고 멈춘다).</li>
 *   <li>마감 30초 전부터 새 쪽을 보내지 않고 진행 중인 호출은 그때 끊는다. 그때까지 옮긴 쪽으로 결과를 만든다(옮긴 쪽이 있으면 succeeded).</li>
 *   <li>서버가 다시 시작되어 임대가 끝난 작업은 다음 시도에서 처음 쪽부터 다시 한다. 쪽별 결과를 따로 저장하지 않기 때문이다(ERD에 그 자리가 없다).</li>
 * </ul>
 * 쪽 이미지는 작업마다 만든 임시 폴더(0700)에 두고 작업이 끝나면 폴더째 지운다. 이미지·Markdown·토큰을 로그에 남기지 않는다.
 */
@Component
public class HandwritingWorker {
    private static final Logger log=LoggerFactory.getLogger(HandwritingWorker.class);
    private final HandwritingConversionService service;private final ConversionService conversions;private final ConversionProperties config;private final HandwritingProperties handwriting;
    private final SourceStorage storage;private final PageRenderer renderer;private final ConversionAiClient ai;private final ObjectMapper mapper;private final Clock clock;
    private final AtomicBoolean closing=new AtomicBoolean();
    private final Semaphore slots;
    private final ThreadPoolExecutor jobs;
    private final ExecutorService calls;
    private final ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("handwriting-heartbeat").factory());

    public HandwritingWorker(HandwritingConversionService service,ConversionService conversions,ConversionProperties config,HandwritingProperties handwriting,SourceStorage storage,
            PageRenderer renderer,ConversionAiClient ai,ObjectMapper mapper,Clock clock) {
        this.service=service;this.conversions=conversions;this.config=config;this.handwriting=handwriting;this.storage=storage;this.renderer=renderer;this.ai=ai;this.mapper=mapper;this.clock=clock;
        slots=new Semaphore(handwriting.jobConcurrency());
        jobs=new ThreadPoolExecutor(handwriting.jobConcurrency(),handwriting.jobConcurrency(),0,TimeUnit.SECONDS,new SynchronousQueue<>(),Thread.ofPlatform().daemon(true).name("handwriting-job").factory(),new ThreadPoolExecutor.AbortPolicy());
        calls=Executors.newFixedThreadPool(handwriting.jobConcurrency()*handwriting.pageConcurrency(),Thread.ofPlatform().daemon(true).name("handwriting-call").factory());
    }

    @Scheduled(fixedDelayString="${capstone.conversion.poll-ms:1000}",initialDelayString="${capstone.conversion.poll-ms:1000}")
    public void tick() { if(config.workerEnabled())dispatch(); }

    /** 빈 자리만큼 작업을 꺼내 실행 자리에 넘긴다. */
    void dispatch() {
        while(!closing.get() && conversions.handwritingReady() && slots.tryAcquire()) {
            boolean handed=false;
            try {
                UUID lease=UUID.randomUUID();JsonNode job=service.claim(lease);if(job==null)return;
                jobs.execute(()->{ try { run(job,lease); } finally { slots.release(); } });handed=true;
            } catch(RuntimeException failure) { log.warn("필기 변환: 작업을 꺼내지 못했다. reason={}",failure.getClass().getSimpleName());return; }
            finally { if(!handed)slots.release(); }
        }
    }

    /** 작업 하나를 꺼내 이 스레드에서 끝까지 돈다(시험용). 꺼낸 작업이 없으면 false다. */
    public boolean runOne() {
        if(closing.get() || !conversions.handwritingReady() || !slots.tryAcquire())return false;
        try { UUID lease=UUID.randomUUID();JsonNode job=service.claim(lease);if(job==null)return false;run(job,lease);return true; }
        finally { slots.release(); }
    }

    private Duration remaining(AtomicReference<Instant> deadline) { return Duration.between(clock.instant(),deadline.get()).minusSeconds(HandwritingProperties.FINISH_MARGIN_SECONDS); }

    void run(JsonNode job,UUID lease) {
        UUID id=UUID.fromString(job.path("id").asString()),user=UUID.fromString(job.path("user_id").asString());
        AtomicBoolean lost=new AtomicBoolean();
        var beat=heartbeat.scheduleAtFixedRate(()->{try{if(!service.heartbeat(id,lease))lost.set(true);}catch(RuntimeException invalid){lost.set(true);}},10,10,TimeUnit.SECONDS);
        Attempt attempt=null;Path work=null;
        try {
            attempt=service.attempt(user,id,lease,UUID.randomUUID());
            work=Files.createTempDirectory("capstone-handwriting-",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path source=work.resolve("source");
            try(var in=storage.open(attempt.objectKey(),attempt.contentSha256(),attempt.byteSize());var out=Files.newOutputStream(source,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
                if(in.transferTo(out)!=attempt.byteSize())throw new IllegalStateException("source size");
            }
            Page[] pages=pages(attempt,lease,source,work,lost);
            if(pages==null || lost.get() || closing.get())return;
            var assembled=HandwritingPages.assemble(mapper,pages,attempt.pageCount());
            Long in=null,out=null;var revisions=mapper.createArrayNode();
            boolean known=attempt.number()==1;long input=0,output=0;
            for(int n=1;n<=attempt.pageCount();n++) {
                Page p=pages[n];if(p==null || !p.answered())continue;
                revisions.addObject().put("page",n).put("engineRevision",p.engineRevision());
                if(!p.usageKnown())known=false;else { input+=p.inputTokens();output+=p.outputTokens(); }
            }
            if(known) { in=input;out=output; }
            service.finish(attempt,lease,assembled.draft(),assembled.failure(),in,out,revisions.isEmpty()?null:revisions);
        } catch(ConversionService.Lost lostLease) { /* 다른 소유자의 상태를 덮어쓰지 않는다. */ }
        catch(Exception failure) {
            if(failure instanceof InterruptedException)Thread.currentThread().interrupt();
            if(attempt!=null && !closing.get() && !lost.get()) {
                try { service.finish(attempt,lease,null,"CONVERSION_FAILED",null,null,null); } catch(RuntimeException ignored) { /* 임대가 끝나면 다음 시도나 마감이 정리한다 */ }
            }
        } finally {
            beat.cancel(false);
            if(work!=null)delete(work);
        }
    }

    /** 쪽들을 차례로 그리고 보낸다. 취소되었거나(임대를 잃음) 서버가 멈추는 중이면 null이다. 칸 0은 쓰지 않는다. */
    private Page[] pages(Attempt attempt,UUID lease,Path source,Path work,AtomicBoolean lost) throws InterruptedException {
        int count=attempt.pageCount();Page[] pages=new Page[count+1];
        Map<Integer,Future<Page>> inflight=new LinkedHashMap<>();
        AtomicReference<String> stopAll=new AtomicReference<>();
        int[] finished={0};
        AtomicReference<Instant> deadline=new AtomicReference<>(attempt.deadline());
        try {
            for(int n=1;n<=count;n++) {
                collect(inflight,pages,attempt,lease,finished);
                if(lost.get() || closing.get())return null;
                String stop=stopAll.get();
                if(stop==null && HandwritingPages.overflowed(pages))stop="TEXT_LIMIT";
                while(stop==null && inflight.size()>=handwriting.pageConcurrency()) {
                    if(!remaining(deadline).isPositive()) { stop="TIMEOUT";break; }
                    Thread.sleep(100);collect(inflight,pages,attempt,lease,finished);
                    if(lost.get() || closing.get())return null;
                    if(stopAll.get()!=null)stop=stopAll.get();
                    else if(HandwritingPages.overflowed(pages))stop="TEXT_LIMIT";
                }
                if(stop==null) {
                    // 쪽 사이마다(보낼 자리가 난 뒤, 다음 쪽을 그리기 전) 임대를 늘리고 취소되었는지 본다. 마감도 DB의 값을 다시 읽는다.
                    Instant current=service.extend(attempt.job(),lease);
                    if(current==null) { lost.set(true);return null; }
                    deadline.set(current);
                    if(!remaining(deadline).isPositive())stop="TIMEOUT";
                }
                if(stop!=null) { done(pages,Page.failed(n,stop),attempt,lease,finished);continue; }
                PageRenderer.Image image;
                try { image=renderer.render(source,attempt.mediaType(),n,work,remaining(deadline)); }
                catch(PageRenderer.Failed failed) { done(pages,Page.failed(n,"CONVERSION_FAILED"),attempt,lease,finished);continue; }
                int page=n;
                inflight.put(n,calls.submit(()->call(attempt,lease,page,image,stopAll,deadline)));
            }
            // 남은 호출을 마감 30초 전까지 기다린다. 그때까지 끝나지 않은 쪽은 끊고 TIMEOUT이다.
            while(!inflight.isEmpty()) {
                collect(inflight,pages,attempt,lease,finished);
                if(lost.get() || closing.get())return null;
                if(inflight.isEmpty())break;
                if(!remaining(deadline).isPositive()) {
                    for(var entry:new ArrayList<>(inflight.entrySet())) { entry.getValue().cancel(true);inflight.remove(entry.getKey());done(pages,Page.failed(entry.getKey(),"TIMEOUT"),attempt,lease,finished); }
                    break;
                }
                Thread.sleep(100);
            }
            return pages;
        } finally {
            for(var future:inflight.values())future.cancel(true);
        }
    }

    private void collect(Map<Integer,Future<Page>> inflight,Page[] pages,Attempt attempt,UUID lease,int[] finished) {
        for(var entry:new ArrayList<>(inflight.entrySet())) {
            if(!entry.getValue().isDone())continue;
            inflight.remove(entry.getKey());
            Page page;
            try { page=entry.getValue().get(); } catch(Exception failure) { page=Page.failed(entry.getKey(),"CONVERSION_FAILED"); }
            done(pages,page,attempt,lease,finished);
        }
    }

    private void done(Page[] pages,Page page,Attempt attempt,UUID lease,int[] finished) {
        pages[page.page()]=page;finished[0]++;
        try { service.progress(attempt.job(),lease,Math.min(60,finished[0])); } catch(RuntimeException ignored) { /* 진행 표시는 결과를 바꾸지 않는다 */ }
    }

    /**
     * 쪽 하나의 AI 호출. 다시 보낼 수 있는 오류(429, 500, 502 MODEL_PROVIDER_ERROR, 503, 504)면 같은 호출 id·같은 본문으로 한 번 더 보낸다(쪽마다 두 번까지).
     * 보내기 직전마다 작업의 호출 수와 서버의 지출을 올린다. 404·405(옛 AI)·401·403과 예산 소진은 남은 쪽도 보내지 않게 stopAll을 세운다.
     */
    private Page call(Attempt attempt,UUID lease,int page,PageRenderer.Image image,AtomicReference<String> stopAll,AtomicReference<Instant> deadline) {
        UUID pageCallId=UUID.randomUUID();byte[] body;
        try { body=ai.body(attempt.trace(),attempt.attempt(),pageCallId,page,image.mediaType(),image.bytes()); }
        catch(AiCallException invalid) { return Page.failed(page,"CONVERSION_FAILED"); }
        String last="UNAVAILABLE";
        for(int call=1;call<=2;call++) {
            if(stopAll.get()!=null)return Page.failed(page,stopAll.get());
            Duration left=remaining(deadline);
            if(!left.isPositive())return Page.failed(page,call==1?"TIMEOUT":last);
            Duration timeout=left.compareTo(Duration.ofSeconds(config.callSeconds()))<0?left:Duration.ofSeconds(config.callSeconds());
            switch(service.reserveCall(attempt.job(),lease)) {
                case SEND -> { }
                default -> { stopAll.compareAndSet(null,"UNAVAILABLE");return Page.failed(page,"UNAVAILABLE"); }
            }
            ConversionAiClient.Reply reply;
            try { reply=ai.send(body,attempt.attempt(),pageCallId,timeout); }
            catch(ConversionAiClient.Timeout late) { return Page.failed(page,"TIMEOUT"); }
            catch(ConversionAiClient.Unreachable down) { return Page.failed(page,"UNAVAILABLE"); }
            catch(InterruptedException interrupted) { Thread.currentThread().interrupt();return Page.failed(page,"TIMEOUT"); }
            int status=reply.status();
            if(status==200)return accept(attempt,page,pageCallId,reply.json());
            boolean retry;
            switch(status) {
                case 404,405,401,403 -> { stopAll.compareAndSet(null,"UNAVAILABLE");return Page.failed(page,"UNAVAILABLE"); }
                case 400,409,413,422 -> { return Page.failed(page,"CONVERSION_FAILED"); }
                case 429,500,503 -> { retry=true;last="UNAVAILABLE"; }
                case 504 -> { retry=true;last="TIMEOUT"; }
                case 502 -> {
                    String code=reply.errorCode();
                    if("INVALID_MODEL_OUTPUT".equals(code) || "OUTPUT_LIMIT_EXCEEDED".equals(code))return Page.failed(page,"INVALID_OUTPUT");
                    if(!"MODEL_PROVIDER_ERROR".equals(code))return Page.failed(page,"UNAVAILABLE");
                    retry=true;last="UNAVAILABLE";
                }
                default -> { return Page.failed(page,"UNAVAILABLE"); }
            }
            if(!retry || call==2)return Page.failed(page,last);
            long wait=Math.min(60,reply.retryAfterSeconds())*1000L;
            if(remaining(deadline).toMillis()<=wait)return Page.failed(page,last);
            try { if(wait>0)Thread.sleep(wait); } catch(InterruptedException interrupted) { Thread.currentThread().interrupt();return Page.failed(page,last); }
        }
        return Page.failed(page,last);
    }

    /** 200 응답을 검사해 쪽 결과로 바꾼다. 어긋나면 그 쪽은 INVALID_OUTPUT이고 글을 쓰지 않는다. */
    private Page accept(Attempt attempt,int page,UUID pageCallId,JsonNode json) {
        if(json==null || !ai.validResponse(json))return Page.failed(page,"INVALID_OUTPUT");
        var context=json.path("context");
        if(!same(context.path("jobId"),attempt.trace()) || !same(context.path("attemptId"),attempt.attempt()) || !same(context.path("pageCallId"),pageCallId)
                || context.path("page").asInt()!=page || !"handwriting".equals(json.path("route").asString()))return Page.failed(page,"INVALID_OUTPUT");
        String provider=json.path("meta").path("provider").asString();
        if(!provider.equals(config.externalProvider())) {
            // 사용자에게 알린 회사와 다른 곳으로 쪽이 나갔다는 뜻이다. 운영자가 알 수 있게 남긴다(작업·쪽 번호와 회사 식별자만).
            log.warn("필기 변환: AI 응답의 모델 회사가 설정과 다르다. 그 쪽의 글을 쓰지 않는다. job={} page={} configured={} actual={}",attempt.job(),page,safe(config.externalProvider()),safe(provider));
            return Page.failed(page,"INVALID_OUTPUT");
        }
        String engine=json.path("engineRevision").asString("");
        if(engine.isBlank())return Page.failed(page,"INVALID_OUTPUT");
        String markdown=Normalizer.normalize(json.path("markdown").asString(""),Normalizer.Form.NFC);
        if(HandwritingPages.length(markdown)>HandwritingPages.MAX_MARKDOWN_CHARS)return Page.failed(page,"INVALID_OUTPUT");
        List<Unknown> unknown=new ArrayList<>();
        for(var item:json.path("unreadable"))unknown.add(new Unknown(item.path("reason").asString(),item.path("hint").asString("")));
        var usage=json.path("usage");boolean known=usage.isObject();
        long in=known?usage.path("inputTokens").asLong():0,out=known?usage.path("outputTokens").asLong():0;
        if(markdown.isBlank())return new Page(page,"unreadable","NO_TEXT",null,List.of(),engine,in,out,known);
        return new Page(page,"converted",null,markdown,unknown,engine,in,out,known);
    }

    private static boolean same(JsonNode value,UUID expected) {
        try { return value.isString() && UUID.fromString(value.asString()).equals(expected); } catch(RuntimeException invalid) { return false; }
    }
    private static String safe(String value) { return value==null?"-":value.replaceAll("[^A-Za-z0-9._:@+-]","?"); }

    private static void delete(Path directory) {
        try(var paths=Files.walk(directory)) { for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p); }
        catch(Exception ignored) { /* 임시 폴더는 컨테이너를 다시 띄우면 사라진다 */ }
    }

    @PreDestroy public void close() { closing.set(true);jobs.shutdownNow();calls.shutdownNow();heartbeat.shutdownNow(); }
}
