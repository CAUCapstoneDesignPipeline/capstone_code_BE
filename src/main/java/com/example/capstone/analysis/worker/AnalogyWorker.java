package com.example.capstone.analysis.worker;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.example.capstone.analysis.service.AiActivationService;
import com.example.capstone.analysis.service.AnalogyRunService;

/**
 * 비슷한 개념 추천 전용 worker(docs #69, api/rules.md "추천 실행 줄"). 분석 작업이 일반 결과를 게시하며 만든 대기 실행을 오래된 순으로 하나씩 선점해
 * AnalogyFlow를 돌리고, 카드를 따로 게시한 뒤 끝난 상태로 닫는다. 분석 worker와 따로 자기 스레드에서 돌아 일반 분석을 기다리게 하지 않는다
 * (스케줄러 스레드는 분석 worker가 오래 쓰므로 tick은 차례만 넘긴다). 실행 중에는 10초마다 살아 있다는 표시를 늘리고, 표시를 잃으면 흐름이 다음 확인에서 멈춘다.
 * 서버가 내려갈 때는 새 실행을 선점하지 않고 돌던 실행을 놓는다. 그 실행은 표시가 끊긴 뒤 다음 프로세스의 선점이 대기로 되돌려 이어 돈다.
 * AI 사용이 꺼지면 대기 중인 실행을 skipped·AI_UNAVAILABLE로 닫는다(분석 worker가 진행 중 작업을 취소하는 것과 같은 때).
 */
@Component
public class AnalogyWorker {
    private static final Logger log=LoggerFactory.getLogger(AnalogyWorker.class);
    private final AnalogyRunService runs;
    private final AnalogyFlow flow;
    private final AiActivationService activation;
    private volatile long disabledRevision=-1;
    private volatile AnalogyRunService.Claimed current;
    private final AtomicBoolean closing=new AtomicBoolean();
    private final AtomicBoolean busy=new AtomicBoolean();
    private final AtomicBoolean scheduled=new AtomicBoolean();
    private final ExecutorService runner=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon(true).name("analogy-worker").factory());
    private final ScheduledExecutorService heartbeats=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("analogy-heartbeat").factory());

    public AnalogyWorker(AnalogyRunService runs,AnalogyFlow flow,AiActivationService activation) {
        this.runs=runs;this.flow=flow;this.activation=activation;
    }

    @Scheduled(fixedDelayString="${capstone.ai.execution.poll-ms:1000}",initialDelayString="${capstone.ai.execution.poll-ms:1000}")
    public void tick() {
        if(closing.get()) return;
        if(!activation.configured()) {
            long revision=activation.stateRevision();
            if(disabledRevision!=revision) { runs.skipQueued();disabledRevision=revision; }
            return;
        }
        disabledRevision=-1;
        if(!activation.workerEnabled() || !scheduled.compareAndSet(false,true)) return;
        try { runner.execute(()->{ try { runOne(); } finally { scheduled.set(false); } }); }
        catch(RuntimeException rejected) { scheduled.set(false); }
    }

    /** 실행 하나를 선점해 끝까지 돌린다. 선점한 것이 있으면(바로 닫은 것 포함) true다. 예외를 던지지 않는다. */
    public boolean runOne() {
        if(closing.get() || !busy.compareAndSet(false,true)) return false;
        try {
            AnalogyRunService.Claimed run;
            try { run=runs.claim(); }
            catch(RuntimeException failure) { log.warn("비슷한 개념 추천 실행을 선점하지 못했다: {}",failure.getClass().getName());return false; }
            if(run==null) return false;
            if(run.skipped()!=null) return true;
            current=run;
            var heartbeat=heartbeats.scheduleAtFixedRate(()->{
                try { if(!runs.heartbeat(run)) run.abandon(); } catch(RuntimeException failure) { run.abandon(); }
            },10,10,TimeUnit.SECONDS);
            try {
                if(closing.get()) run.abandon();
                var outcome=run.lost()?null:flow.run(run);
                if(outcome!=null && !run.lost()) runs.finish(run,outcome);
            } catch(AnalogyRunService.LeaseLostException lost) { /* 다른 실행자가 가져갔거나 노트가 지워졌다. 쓰지 않는다. */ }
            catch(RuntimeException failure) {
                // 닫지 못한 실행은 표시가 끊긴 뒤 다음 선점이 대기로 되돌려 이어 돈다. 내용은 남기지 않고 종류만 남긴다.
                log.warn("비슷한 개념 추천 실행을 닫지 못했다: {} job={}",failure.getClass().getName(),run.jobId());
            } finally { heartbeat.cancel(false);current=null; }
            return true;
        } finally { busy.set(false); }
    }

    @PreDestroy void close() {
        closing.set(true);
        var run=current;if(run!=null) run.abandon();
        runner.shutdown();heartbeats.shutdownNow();
    }
}
