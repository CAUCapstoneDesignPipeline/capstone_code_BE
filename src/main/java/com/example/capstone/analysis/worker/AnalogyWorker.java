package com.example.capstone.analysis.worker;

import java.util.UUID;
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
import com.example.capstone.analysis.repository.AnalogyRunRepository;
import com.example.capstone.analysis.service.AiActivationService;
import com.example.capstone.analysis.service.AnalogyIndexService;
import com.example.capstone.analysis.service.AnalogyRunService;

/**
 * 비슷한 개념 추천 전용 worker(docs #69, api/rules.md "추천 실행 줄"). 분석 작업이 일반 결과를 게시하며 만든 대기 실행을 오래된 순으로 하나씩 선점해
 * AnalogyFlow를 돌리고, 카드를 따로 게시한 뒤 끝난 상태로 닫는다. 분석 worker와 따로 자기 스레드에서 돌아 일반 분석을 기다리게 하지 않는다
 * (스케줄러 스레드는 분석 worker가 오래 쓰므로 tick은 차례만 넘긴다). 실행 중에는 heartbeat(기본 10초)마다 살아 있다는 표시를 늘리고, 표시를 잃으면 흐름이 다음 확인에서 멈춘다.
 * 선점하기 전에 색인부터 한다(docs #85). 가장 오래된 대기 실행의 계정에서 대기 실행의 요청 노트 가운데 색인이 지금 본문과 맞게 끝나지 않은 것을 대기 순서로 골라
 * 한 걸음에 AI 호출 하나씩, 색인할 노트가 남아 있는 동안 worker 주기를 기다리지 않고 걸음을 이어 한다(실행을 끝까지 돌릴 때처럼 한 차례가 길어질 수 있다).
 * 걸음 앞마다 그 계정의 대기 실행에 닫기 규칙을 먼저 적용하고, 그 계정의 대기 노트가 모두 색인되면(연속 실패가 상한에 닿았거나 너무 긴 노트는 기다리지 않는다)
 * 같은 차례에서 가장 오래된 대기 실행을 선점한다. 그 계정의 분석 작업이 대기·실행 중이거나 이어 실행을 기다리는 노트가 있으면 곧 대기 실행이 더 생기므로 색인만 하고
 * 선점하지 않는다. 그래서 함께 올린 노트가 서로의 후보가 된다. 줄은 하나라 그동안 다른 계정의 대기 실행도 기다린다. 서버가 내려가거나, 일반 분석이 돌아 임베딩을 보내지 못했거나,
 * 걸음이 실패하면 선점하지 않고 돌아와 다음 차례에 잇는다. 임베딩은 걸음마다 일반 분석을 보고, 분할은 AI 동시 호출의 한 자리를 일반 분석에 남긴다.
 * AI가 잠깐 준비되지 않았으면(분석 worker와 같은 기준) 선점하지 않고 대기로 둔다. AI 사용이 꺼지면 대기 중인 실행과 표시가 끊긴 실행 중 행을
 * skipped·AI_UNAVAILABLE로 닫는다(서버가 뜰 때 꺼져 있으면 한 번, 켜져 있다가 꺼지면 그 뒤 CLOSE_WINDOW 동안 tick마다). 서버가 내려갈 때는 새 실행을 선점하지 않고 돌던 흐름을 멈춘 뒤 그 실행을 바로 대기로 되돌린다
 * (흐름이 곧 멈추지 않으면 표시가 끊긴 뒤 다음 프로세스의 선점이 이어받는다).
 */
@Component
public class AnalogyWorker {
    private static final Logger log=LoggerFactory.getLogger(AnalogyWorker.class);
    /** 서버가 내려갈 때 돌던 흐름이 멈추기를 기다리는 시간. */
    static final long STOP_WAIT_SECONDS=5;
    private final AnalogyRunService runs;
    private final AnalogyFlow flow;
    private final AiActivationService activation;
    private final AnalogyIndexService index;
    private volatile AnalogyRunService.Claimed current;
    /** AI 사용이 꺼진 tick이 대기·표시가 끊긴 실행을 닫는 기간(꺼진 뒤부터). 실행의 lease 길이의 두 배라 그때 돌던 실행의 표시가 끊기는 것까지 본다. */
    static final java.time.Duration CLOSE_WINDOW=java.time.Duration.ofSeconds(2L*AnalogyRunRepository.LEASE_SECONDS);
    /** 이 프로세스에서 AI 사용이 켜진 적이 있는가, 꺼진 때(System.nanoTime, 켜져 있으면 0). */
    private volatile boolean wasOn;
    private volatile long offSince;
    private final AtomicBoolean closing=new AtomicBoolean();
    private final AtomicBoolean busy=new AtomicBoolean();
    private final AtomicBoolean scheduled=new AtomicBoolean();
    private final ExecutorService runner=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon(true).name("analogy-worker").factory());
    private final ScheduledExecutorService heartbeats=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("analogy-heartbeat").factory());

    private final com.example.capstone.analysis.config.AnalogyProperties properties;

    public AnalogyWorker(AnalogyRunService runs,AnalogyFlow flow,AiActivationService activation,AnalogyIndexService index,
            com.example.capstone.analysis.config.AnalogyProperties properties) {
        this.runs=runs;this.flow=flow;this.activation=activation;this.index=index;this.properties=properties;
    }

    /** 서버가 뜰 때 AI 사용이 꺼져 있으면 남아 있던 대기·표시가 끊긴 실행을 한 번 닫는다(분석 worker가 진행 중 작업을 취소하는 것과 같은 때). */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void startup() { if(!activation.configured()) skipQueued(); }

    @Scheduled(fixedDelayString="${capstone.ai.execution.poll-ms:1000}",initialDelayString="${capstone.ai.execution.poll-ms:1000}")
    public void tick() {
        if(closing.get()) return;
        if(!activation.configured()) {
            // 켜져 있다가 꺼진 뒤 CLOSE_WINDOW 동안은 tick마다 닫는다. 꺼지는 순간과 겹쳐 커밋된 대기 행과, 그때 돌던 실행이 표시를 잃은 행까지 닫기 위해서다.
            // 그 뒤에는 새 대기 행이 생기지 않고(작업의 완료가 AI 사용을 확인한다) 표시도 더 끊기지 않으므로 DB를 보지 않는다(분석 worker가 꺼진 동안 DB를 보지 않는 것과 같다).
            long since=offSince;
            if(since==0) { offSince=since=System.nanoTime()|1; }
            if(wasOn && System.nanoTime()-since<CLOSE_WINDOW.toNanos()) skipQueued();
            return;
        }
        offSince=0;wasOn=true;
        if(!activation.workerEnabled() || !scheduled.compareAndSet(false,true)) return;
        try { runner.execute(()->{ try { runOne(); } finally { scheduled.set(false); } }); }
        catch(RuntimeException rejected) { scheduled.set(false); }
    }

    private void skipQueued() {
        try { runs.skipQueued(); } catch(RuntimeException failure) { log.warn("AI가 꺼져 추천 실행을 닫지 못했다: {}",failure.getClass().getName()); }
    }

    /**
     * 한 차례: 줄의 맨 앞 계정에 색인할 대기 노트가 남아 있는 동안 AI 호출 하나씩 걸음을 이어 색인하고(worker 주기를 기다리지 않는다), 더 없으면 실행 하나를 선점해
     * 끝까지 돌린다. 걸음마다 서버 종료, AI 준비, 닫기 규칙, 색인할 노트를 다시 본다. 서버가 내려가거나 AI가 준비되지 않았거나 걸음을 보내지 못했거나(일반 분석,
     * 다른 임베딩) 걸음이 실패하면 선점하지 않고 돌아와 다음 tick에 잇는다(같은 노트를 쉬지 않고 연달아 실패시키지 않는다).
     * 색인했거나 선점했거나 대기 실행을 닫았으면 true다. 예외를 던지지 않는다.
     */
    public boolean runOne() {
        if(closing.get() || !busy.compareAndSet(false,true)) return false;
        try {
            boolean worked=false;
            AnalogyRunService.Front front;
            while(true) {
                // 서버가 내려가는 중이면 걸음 사이에서 바로 빠져나온다(색인 걸음은 lease가 없어 되돌릴 실행이 없다).
                if(closing.get()) return worked;
                // AI가 잠깐 준비되지 않았으면 색인도 선점도 하지 않는다(대기 행은 그대로 남아 돌아오면 돈다).
                if(!activation.available()) return worked;
                // 줄의 맨 앞 계정의 대기 실행에 닫기 규칙을 먼저 적용하고 그 계정에서 색인할 대기 노트를 고른다. 닫은 실행의 노트는 한가할 때 채우기가 다시 볼 수 있다.
                UUID note;
                try {
                    front=runs.front();
                    if(front.closed()) { index.wake();worked=true; }
                    note=front.user()==null?null:index.ahead(front.user());
                } catch(RuntimeException failure) { log.warn("비슷한 개념 추천의 실행 앞 색인을 고르지 못했다: {}",failure.getClass().getName());return worked; }
                // AI가 이 기능만 꺼 두었으면(index.ready()가 false) 색인하지 않고 선점해 흐름의 index.ready()가 닫는다(AI_UNAVAILABLE).
                if(note==null || !index.ready()) break;
                // 색인할 것이 있으면 한 걸음 하고 다음 걸음을 바로 본다. 보내지 못했으면(HELD) 선점하지 않고 넘기고, 실패한 걸음 뒤에도 돌아와 다음 tick에 잇는다.
                var step=index.indexAhead(front.user(),note,closing::get);
                if(step==AnalogyIndexService.Step.HELD) return worked;
                if(step==AnalogyIndexService.Step.FAILED) return true;
                worked=true;
            }
            AnalogyRunService.Claimed run;
            try { run=runs.claim(front.user()); }
            catch(RuntimeException failure) { log.warn("비슷한 개념 추천 실행을 선점하지 못했다: {}",failure.getClass().getName());return worked; }
            if(run==null) return worked;
            // 대기·실행 중 실행의 요청 노트는 한가할 때 채우기가 고르지 않는다. 실행이 끝나면 쉬고 있던 채우기를 깨워 그 노트도 다시 보게 한다.
            if(run.skipped()!=null) { index.wake();return true; }
            current=run;
            ScheduledFuture<?> heartbeat=null;
            try {
                long every=properties.heartbeatInterval().toMillis();
                heartbeat=heartbeats.scheduleAtFixedRate(beat(run),every,every,TimeUnit.MILLISECONDS);
                if(closing.get()) run.abandon();
                var outcome=run.lost()?null:flow.run(run);
                if(outcome!=null && !run.lost()) runs.finish(run,outcome);
            } catch(AnalogyRunService.LeaseLostException lost) { /* 다른 실행자가 가져갔거나 노트가 지워졌다. 쓰지 않는다. */ }
            // 서버가 내려가는 중이다. close가 이 실행(current)을 보았으면 멈추기를 기다려 대기로 되돌리고, 그 전에 지나갔으면 lease 만료로 다음 선점이 되돌린다.
            catch(java.util.concurrent.RejectedExecutionException closed) { run.abandon(); }
            catch(RuntimeException failure) {
                // 닫지 못한 실행은 표시가 끊긴 뒤 다음 선점이 대기로 되돌려 이어 돈다. 내용은 남기지 않고 종류만 남긴다.
                log.warn("비슷한 개념 추천 실행을 닫지 못했다: {} job={}",failure.getClass().getName(),run.jobId());
            } finally { if(heartbeat!=null) heartbeat.cancel(false);current=null;index.wake(); }
            return true;
        } finally { busy.set(false); }
    }
    /**
     * 살아 있다는 표시를 늘린다. 표시를 잃었다고 확인되면(다른 실행자가 가져갔거나 노트가 지워짐) 바로 놓고,
     * 늘리다 예외가 나면 마지막으로 늘린 때부터 lease 길이가 지나기 전까지는 다음 차례에 다시 해 본다.
     */
    private Runnable beat(AnalogyRunService.Claimed run) {
        AtomicLong last=new AtomicLong(System.nanoTime());
        return ()->{
            try { if(runs.heartbeat(run)) last.set(System.nanoTime());else run.abandon(); }
            catch(RuntimeException failure) {
                if(System.nanoTime()-last.get()>=TimeUnit.SECONDS.toNanos(AnalogyRunRepository.LEASE_SECONDS)) run.abandon();
            }
        };
    }

    @PreDestroy void close() {
        closing.set(true);
        var run=current;if(run!=null) run.abandon();
        runner.shutdown();
        // 흐름은 다음 확인(AI 호출 앞, 재전송 대기 중)에서 멈춘다. 잠깐 기다려도 끝나지 않으면(긴 호출이 나가 있음) 표시가 끊기기를 기다리는 지금 방식에 맡긴다.
        boolean stopped=!busy.get();
        try { for(long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(STOP_WAIT_SECONDS);!stopped && System.nanoTime()-until<0;stopped=!busy.get()) Thread.sleep(50); }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        heartbeats.shutdownNow();
        // 흐름이 멈췄으면 그 실행을 바로 대기로 되돌린다(다음 프로세스가 표시가 끊기기를 기다리지 않고, 되돌린 횟수도 쌓이지 않는다).
        if(run!=null && stopped) {
            try { runs.release(run); } catch(RuntimeException failure) { log.warn("내려가며 추천 실행을 대기로 되돌리지 못했다: {} job={}",failure.getClass().getName(),run.jobId()); }
        }
    }
}
