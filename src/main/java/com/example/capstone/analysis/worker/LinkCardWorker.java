package com.example.capstone.analysis.worker;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.example.capstone.analysis.config.LinkCardProperties;
import com.example.capstone.analysis.repository.LinkRunRepository;
import com.example.capstone.analysis.service.AiActivationService;
import com.example.capstone.analysis.service.LinkRunService;

/**
 * 연결형 카드 전용 worker(docs #92, api/rules.md "연결형 카드" 1단계). 분석 작업이 일반 결과를 게시하며 만든 대기 실행을 오래된 순으로 하나씩 선점해 LinkCardFlow를 돌리고,
 * 카드를 따로 게시한 뒤 끝난 상태로 닫는다. 자기 스레드에서 돌아 분석 worker와 비슷한 개념 worker를 기다리게 하지 않는다. 실행은 서버 전체에서 한 번에 하나이고,
 * 기다리거나 도는 분석 작업이나 대기·실행 중인 비슷한 개념 실행이 있으면 선점하지 않는다(LinkRunRepository.claim). 실행 중에는 heartbeat마다 살아 있다는 표시를 늘린다.
 * 카드를 저장할 쪽(LinkCardPublisher)이 아직 없으면 아무것도 하지 않는다. AI 사용이 꺼지면 대기 중인 실행과 표시가 끊긴 실행 중 행을 skipped·AI_UNAVAILABLE로 닫고,
 * AI가 이 기능의 profile을 readiness에 내지 않으면 선점한 실행을 같은 이유로 닫는다. 서버가 내려갈 때는 새 실행을 선점하지 않고 돌던 흐름을 멈춘 뒤 그 실행을 대기로 되돌린다.
 */
@Component
public class LinkCardWorker {
    private static final Logger log=LoggerFactory.getLogger(LinkCardWorker.class);
    static final long STOP_WAIT_SECONDS=5;
    static final Duration CLOSE_WINDOW=Duration.ofSeconds(2L*LinkRunRepository.LEASE_SECONDS);
    private final LinkRunService runs;
    private final LinkCardFlow flow;
    private final AiActivationService activation;
    private final LinkCardProperties properties;
    private volatile LinkRunService.Claimed current;
    private volatile boolean wasOn,missingLogged;
    private volatile long offSince;
    private final AtomicBoolean closing=new AtomicBoolean();
    private final AtomicBoolean busy=new AtomicBoolean();
    private final AtomicBoolean scheduled=new AtomicBoolean();
    private final ExecutorService runner=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon(true).name("link-card-worker").factory());
    private final ScheduledExecutorService heartbeats=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("link-card-heartbeat").factory());

    public LinkCardWorker(LinkRunService runs,LinkCardFlow flow,AiActivationService activation,LinkCardProperties properties) {
        this.runs=runs;this.flow=flow;this.activation=activation;this.properties=properties;
    }

    @Scheduled(fixedDelayString="${capstone.ai.execution.poll-ms:1000}",initialDelayString="${capstone.ai.execution.poll-ms:1000}")
    public void tick() {
        if(closing.get()) return;
        if(!activation.configured()) {
            long since=offSince;
            if(since==0) { offSince=since=System.nanoTime()|1; }
            if(wasOn && System.nanoTime()-since<CLOSE_WINDOW.toNanos()) {
                try { runs.skipQueued(); } catch(RuntimeException failure) { log.warn("AI가 꺼져 연결형 카드 실행을 닫지 못했다: {}",failure.getClass().getName()); }
            }
            return;
        }
        offSince=0;wasOn=true;
        if(!activation.workerEnabled() || !scheduled.compareAndSet(false,true)) return;
        try { runner.execute(()->{ try { runOne(); } finally { scheduled.set(false); } }); }
        catch(RuntimeException rejected) { scheduled.set(false); }
    }

    /** 실행 하나를 선점해 끝까지 돌린다. 선점했으면 true다. 예외를 던지지 않는다. */
    public boolean runOne() {
        if(closing.get() || !busy.compareAndSet(false,true)) return false;
        try {
            if(runs.publisher()==null) {
                if(!missingLogged) { missingLogged=true;log.info("연결형 카드 저장소가 없어 실행을 돌리지 않는다"); }
                return false;
            }
            if(!activation.available()) return false;
            LinkRunService.Claimed run;
            try { run=runs.claim(); }
            catch(RuntimeException failure) { log.warn("연결형 카드 실행을 선점하지 못했다: {}",failure.getClass().getName());return false; }
            if(run==null) return false;
            if(run.skipped()!=null) return true;
            if(!flow.ready()) { runs.skip(run,"AI_UNAVAILABLE");return true; }
            current=run;
            ScheduledFuture<?> heartbeat=null;
            try {
                long every=properties.heartbeatInterval().toMillis();
                heartbeat=heartbeats.scheduleAtFixedRate(beat(run),every,every,TimeUnit.MILLISECONDS);
                if(closing.get()) run.abandon();
                var outcome=run.lost()?null:flow.run(run);
                if(outcome!=null && !run.lost()) runs.finish(run,outcome);
            } catch(LinkRunService.LeaseLostException lost) { /* 다른 실행자가 가져갔거나 노트가 지워졌다. 쓰지 않는다. */ }
            catch(java.util.concurrent.RejectedExecutionException closed) { run.abandon(); }
            catch(RuntimeException failure) {
                // 닫지 못한 실행은 표시가 끊긴 뒤 다음 선점이 대기로 되돌려 이어 돈다. 내용은 남기지 않고 종류만 남긴다.
                log.warn("연결형 카드 실행을 닫지 못했다: {} job={}",failure.getClass().getName(),run.jobId());
            } finally { if(heartbeat!=null) heartbeat.cancel(false);current=null; }
            return true;
        } finally { busy.set(false); }
    }
    private Runnable beat(LinkRunService.Claimed run) {
        AtomicLong last=new AtomicLong(System.nanoTime());
        return ()->{
            try { if(runs.heartbeat(run)) last.set(System.nanoTime());else run.abandon(); }
            catch(RuntimeException failure) {
                if(System.nanoTime()-last.get()>=TimeUnit.SECONDS.toNanos(LinkRunRepository.LEASE_SECONDS)) run.abandon();
            }
        };
    }

    @PreDestroy void close() {
        closing.set(true);
        var run=current;if(run!=null) run.abandon();
        runner.shutdown();
        boolean stopped=!busy.get();
        try { for(long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(STOP_WAIT_SECONDS);!stopped && System.nanoTime()-until<0;stopped=!busy.get()) Thread.sleep(50); }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        heartbeats.shutdownNow();
        if(run!=null && stopped) {
            try { runs.release(run); } catch(RuntimeException failure) { log.warn("내려가며 연결형 카드 실행을 대기로 되돌리지 못했다: {} job={}",failure.getClass().getName(),run.jobId()); }
        }
    }
}
