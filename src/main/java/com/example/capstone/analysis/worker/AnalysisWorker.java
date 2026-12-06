package com.example.capstone.analysis.worker;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.service.AiActivationService;
import com.example.capstone.analysis.service.ExternalKnowledgeService;
import com.example.capstone.analysis.service.AnalogyIndexService;

@Component
public class AnalysisWorker {
    private static final Logger log=LoggerFactory.getLogger(AnalysisWorker.class);
    private final AnalysisWorkService work;
    private final AiActivationService activation;
    private final ObjectProvider<AnalysisPipeline> pipeline;
    private final ExternalKnowledgeService externalKnowledge;
    private final AnalogyFlow analogyFlow;
    private final AnalogyIndexService analogyIndex;
    private volatile long disabledRevision=-1;
    private final AtomicBoolean closing=new AtomicBoolean();
    private final AtomicBoolean busy=new AtomicBoolean();
    private final ScheduledExecutorService heartbeats=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("analysis-heartbeat").factory());
    public AnalysisWorker(AnalysisWorkService work,AiActivationService activation,ObjectProvider<AnalysisPipeline> pipeline,ExternalKnowledgeService externalKnowledge,
            AnalogyFlow analogyFlow,AnalogyIndexService analogyIndex) {
        this.work=work;this.activation=activation;this.pipeline=pipeline;this.externalKnowledge=externalKnowledge;this.analogyFlow=analogyFlow;this.analogyIndex=analogyIndex;
    }
    @Scheduled(fixedDelayString="${capstone.ai.execution.poll-ms:1000}",initialDelayString="${capstone.ai.execution.poll-ms:1000}")
    public void tick() {
        if(!activation.configured()) { long revision=activation.stateRevision();if(disabledRevision!=revision) { work.cancelActive();disabledRevision=revision; } }
        else { disabledRevision=-1;if(activation.workerEnabled())runOne(); }
    }
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void startup() { if(!activation.configured()) { work.cancelActive();disabledRevision=activation.stateRevision(); } }
    public boolean runOne() {
        if(closing.get() || !activation.configured() || !busy.compareAndSet(false,true)) return false;
        try {
            if(!activation.available()) { work.expire();return false; }
            var queued=work.claim();
            // 대기 작업이 없을 때만 대체된 명시 요청을 이어 실행한다.
            final var claimed=queued!=null?queued:work.resume(pipeline.getObject().policyFingerprint())?work.claim():null;
            // 분석할 작업이 없을 때만 카드 외부 지식을 하나 채우고, 그것도 없으면 비슷한 개념 추천의 문단 색인을 AI 호출 하나만큼 채운다.
            // AI의 처리 자리를 분석과 나눠 쓰지 않는다.
            if(claimed==null) return externalKnowledge.runOne() || analogyIndex.runIdle();
            AtomicBoolean lost=new AtomicBoolean();
            var heartbeat=heartbeats.scheduleAtFixedRate(()->{
                try { if(!work.heartbeat(claimed)) lost.set(true); } catch(RuntimeException failure) { lost.set(true); }
            },10,10,TimeUnit.SECONDS);
            AnalogyFlow.Outcome analogy=null;int published=AnalogyFlow.NOT_PUBLISHED;
            try {
                if(!work.current(claimed,pipeline.getObject().policyFingerprint())) return true;
                var output=pipeline.getObject().run(claimed);
                if(closing.get()) return true;
                // 기존 두 흐름이 끝난 뒤 비슷한 개념 추천. 꺼진 계정이면 null이고, 켜진 계정에서도 어떤 실패도 던지지 않는다.
                analogy=analogyFlow.run(claimed);
                if(closing.get()) { analogy=null;return true; }
                if(!lost.get() && activation.configured()) {
                    if(analogy==null) work.complete(claimed,output);
                    else published=complete(claimed,output,analogy);
                }
                else work.fail(claimed,"CANCELLED");
            } catch(AnalysisWorkService.LeaseLostException stale) {
                // 비활성 epoch만 취소한다. 다른 lease/input 소유자의 결과는 건드리지 않는다.
                work.retireDisabled(claimed);
            } catch(AiCallException failure) { work.fail(claimed,failure.reason().name()); }
            catch(RuntimeException failure) { work.fail(claimed,"INTERNAL"); }
            finally { heartbeat.cancel(false);if(analogy!=null) analogyFlow.record(claimed,analogy,published); }
            return true;
        } finally { busy.set(false); }
    }
    /** 카드 저장이 실패하면 그 트랜잭션은 기존 결과까지 되돌아갔으므로 카드 없이 다시 게시한다. 게시한 카드 수 또는 AnalogyFlow의 NOT_PUBLISHED·CARDS_FAILED. */
    private int complete(AnalysisPipeline.Work claimed,AnalysisPipeline.PipelineOutput output,AnalogyFlow.Outcome analogy) {
        try { return work.complete(claimed,output,analogy.cards())?analogy.cards().size():AnalogyFlow.NOT_PUBLISHED; }
        catch(AnalysisWorkService.AnalogyPublishException failed) {
            log.warn("비슷한 개념 카드를 저장하지 못해 카드 없이 게시한다: {} job={}",failed.getCause()==null?failed.getClass().getName():failed.getCause().getClass().getName(),claimed.id());
            return work.complete(claimed,output,java.util.List.of())?AnalogyFlow.CARDS_FAILED:AnalogyFlow.NOT_PUBLISHED;
        }
    }
    @PreDestroy void close() { closing.set(true);heartbeats.shutdownNow(); }
}
