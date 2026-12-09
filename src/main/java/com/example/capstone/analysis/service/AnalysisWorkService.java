package com.example.capstone.analysis.service;

import java.time.Instant;
import java.util.UUID;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.repository.AnalysisWorkRepository;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.user.repository.AppUserRepository;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;

@Service
public class AnalysisWorkService {
    /** 실행 기한. single은 접수부터, batch는 실행을 시작할 때부터 센다. */
    public static final long RUN_SECONDS=900;
    /** batch 작업이 시작하지 못하고 기다릴 수 있는 시간. 지나면 TIMEOUT으로 끝난다(AI가 오래 꺼져 있을 때 대기열이 쌓이지 않게). */
    public static final java.time.Duration BATCH_QUEUE_LIMIT=java.time.Duration.ofHours(24);
    private final AnalysisWorkRepository repository;
    private final com.example.capstone.analysis.config.AiFeatureGate gate;
    private final com.example.capstone.analysis.config.AiPipelineConfiguration configuration;
    private final AppUserRepository users;
    private final AnalysisInvalidationService invalidation;
    private final com.example.capstone.analysis.repository.AnalysisResultRepository results;
    private final ExternalKnowledgeService externalKnowledge;
    private final com.example.capstone.analysis.repository.AnalogyRunRepository analogyRuns;
    private final com.example.capstone.global.feature.service.FeatureFlagService features;
    private final com.example.capstone.analysis.config.AnalysisBatchProperties batch;
    private final com.example.capstone.reminder.service.ReminderSenseQueue reminderSense;
    private final com.example.capstone.analysis.repository.LinkRunRepository linkRuns;
    private final LinkCardFlag linkCards;
    private final org.springframework.beans.factory.ObjectProvider<LinkCardPublisher> linkPublishers;
    public AnalysisWorkService(AnalysisWorkRepository repository,AppUserRepository users,com.example.capstone.analysis.repository.AnalysisResultRepository results,AnalysisInvalidationService invalidation,com.example.capstone.analysis.config.AiFeatureGate gate,com.example.capstone.analysis.config.AiPipelineConfiguration configuration,ExternalKnowledgeService externalKnowledge,com.example.capstone.analysis.repository.AnalogyRunRepository analogyRuns,com.example.capstone.global.feature.service.FeatureFlagService features,com.example.capstone.analysis.config.AnalysisBatchProperties batch,com.example.capstone.reminder.service.ReminderSenseQueue reminderSense,
            com.example.capstone.analysis.repository.LinkRunRepository linkRuns,LinkCardFlag linkCards,org.springframework.beans.factory.ObjectProvider<LinkCardPublisher> linkPublishers) { this.repository=repository;this.users=users;this.results=results;this.invalidation=invalidation;this.gate=gate;this.configuration=configuration;this.externalKnowledge=externalKnowledge;this.analogyRuns=analogyRuns;this.features=features;this.batch=batch;this.reminderSense=reminderSense;this.linkRuns=linkRuns;this.linkCards=linkCards;this.linkPublishers=linkPublishers; }
    @Transactional
    public JsonNode submit(UUID user,UUID note) { return submit(user,note,null); }
    @Transactional
    public JsonNode submit(UUID user,UUID note,String policyDigest) {
        users.lockById(user).orElseThrow(()->new ApiException(ErrorCode.UNAUTHENTICATED,"로그인이 필요합니다."));
        if(!gate.allowed()) throw new ApiException(ErrorCode.AI_UNAVAILABLE,"AI 분석은 아직 사용할 수 없습니다.",java.util.Map.of("reason","MISCONFIGURED"));
        String extractor=policyDigest==null?"ai-integration-2026-10-30-adopted.1":"policy:"+policyDigest;
        String previous=repository.latestPolicy(user);
        if(policyDigest!=null && previous!=null && !previous.equals(extractor)) invalidation.policyChanged(user);
        repository.retireUnresumable(user,note);
        repository.lockRuntime();
        if(!gate.stillAllowed())throw new ApiException(ErrorCode.AI_UNAVAILABLE,"AI 분석은 아직 사용할 수 없습니다.",java.util.Map.of("reason","MISCONFIGURED"));
        return enqueue(user,note,extractor,true);
    }
    /** 대기 작업이 없을 때 대체된 명시 요청 하나를 최신 내용으로 다시 접수한다. 새 POST가 아니므로 정책 변경 판단은 실행 시점에 한다. */
    @Transactional
    public boolean resume(String policyDigest) {
        if(!gate.allowed()) return false;
        JsonNode next=repository.nextRerequested();if(next==null) return false;
        UUID user=UUID.fromString(next.path("userId").asString()),note=UUID.fromString(next.path("noteId").asString());
        if(users.lockById(user).isEmpty() || !repository.lockRerequested(user,note)) return false;
        repository.clearRerequest(user,note);
        repository.lockRuntime();
        if(!gate.stillAllowed()) return false;
        try { enqueue(user,note,policyDigest==null?"ai-integration-2026-10-30-adopted.1":"policy:"+policyDigest,false);return true; }
        catch(ApiException skipped) { return false; }
    }
    /**
     * 일괄 접수(docs #63 "일괄 분석 접수와 분석 순서"). 대상 노트마다 batch 작업을 만들고 만든 수를 준다. 노트는 호출자가 소유를 확인했다.
     * notes가 null이면 이 사용자의 노트 전부를 본다. 넘어가는 노트(빈 본문, 50,000자 초과, 이미 분석됨, 이미 대기·진행)는 오류가 아니다.
     * 비교할 노트 묶음과 실행 기한은 선점할 때 정하고, 접수 뒤 {@link #BATCH_QUEUE_LIMIT} 안에 시작하지 못하면 시간 초과로 끝난다.
     * 이 계정의 기다리는 일괄 작업은 maxWaiting개까지다. 자리가 모자라면 최근에 고친 노트부터 접수하고 나머지는 넘긴다.
     */
    @Transactional
    public int submitBatch(UUID user,List<UUID> notes,String policyDigest) {
        users.lockById(user).orElseThrow(()->new ApiException(ErrorCode.UNAUTHENTICATED,"로그인이 필요합니다."));
        if(!gate.allowed()) throw new ApiException(ErrorCode.AI_UNAVAILABLE,"AI 분석은 아직 사용할 수 없습니다.",java.util.Map.of("reason","MISCONFIGURED"));
        String extractor=policyDigest==null?"ai-integration-2026-10-30-adopted.1":"policy:"+policyDigest;
        String previous=repository.latestPolicy(user);
        if(policyDigest!=null && previous!=null && !previous.equals(extractor)) invalidation.policyChanged(user);
        repository.retireUnresumableAll(user);
        repository.lockRuntime();
        if(!gate.stillAllowed())throw new ApiException(ErrorCode.AI_UNAVAILABLE,"AI 분석은 아직 사용할 수 없습니다.",java.util.Map.of("reason","MISCONFIGURED"));
        return repository.createBatch(user,notes,Instant.now().plus(BATCH_QUEUE_LIMIT),extractor,batch.waiting());
    }
    private JsonNode enqueue(UUID user,UUID note,String extractor,boolean explicit) {
        repository.retireUnresumable(user,note);
        JsonNode active=repository.active(user,note);
        if(active!=null) {
            // 기다리던 일괄 작업의 노트를 사용자가 직접 요청하면 새 작업을 만들지 않고 그 작업을 단건으로 올린다. 실행 중이면 그대로 둔다.
            if(explicit && AnalysisWorkRepository.BATCH.equals(active.path("queue_class").asString())) {
                UUID id=UUID.fromString(active.path("id").asString());
                if(repository.promote(id,RUN_SECONDS)) return repository.job(user,id);
            }
            return active;
        }
        List<JsonNode> documents=repository.documents(user,note);
        JsonNode primary=documents.stream().filter(n->n.path("noteId").asString().equals(note.toString())).findFirst()
                .orElseThrow(()->new ApiException(ErrorCode.NOT_FOUND,"삭제된 노트입니다"));
        String body=primary.path("body").asString();
        if(body.codePointCount(0,body.length())>50000) throw new ApiException(ErrorCode.VALIDATION_FAILED,"분석할 노트는 50,000자 이하여야 합니다.");
        repository.lockRuntime();
        if(!gate.stillAllowed())throw new ApiException(ErrorCode.AI_UNAVAILABLE,"AI 분석은 아직 사용할 수 없습니다.",java.util.Map.of("reason","MISCONFIGURED"));
        UUID job=UUID.randomUUID();
        repository.create(job,user,note,primary.path("noteVersion").asInt(),primary.path("inputRevision").asLong(),Instant.now().plusSeconds(RUN_SECONDS),extractor,explicit);
        documents.forEach(doc->repository.snapshot(job,user,doc)); return repository.job(user,job);
    }
    @Transactional
    public Work claim() {
        if(!gate.allowed()) { cancelActive();return null; }
        UUID token=UUID.randomUUID(); JsonNode job=repository.claim(token,RUN_SECONDS); if(job==null) return null;
        UUID id=UUID.fromString(job.path("id").asString()),user=UUID.fromString(job.path("user_id").asString());
        if(!repository.lockRuntimeCurrent(id) || !gate.stillAllowed()) { repository.cancelJob(id);return null; }
        // 단건 작업은 접수할 때 묶음을 만들었으므로 여기서 묶음이 없는 작업은 일괄 접수가 만든 작업(또는 그것을 올린 작업)뿐이다.
        if(repository.snapshotCount(user,id)==0 && !snapshotAtStart(user,id,UUID.fromString(job.path("note_id").asString()))) { repository.cancelJob(id);return null; }
        return new Work(id,user,UUID.fromString(job.path("note_id").asString()),token,job.path("graph_revision").asLong(),
                Instant.parse(job.path("deadline").asString()),repository.snapshots(user,id),job.path("extractor").asString());
    }
    /**
     * 일괄 작업은 실행을 시작할 때 비교할 노트 묶음을 만든다. 접수할 때 만들면 한꺼번에 들어온 노트가 모두 같은(가장 최근에 고친) 묶음을 받고,
     * 기다리는 동안 노트를 고치면 실행하자마자 대체된다. 작업의 판(version·input_revision)도 이때의 값으로 맞춘다.
     * 기다리는 동안 본문이 분석 한도(50,000자)를 넘게 고쳐졌으면 묶음을 만들지 않고 false다(단건 접수가 거절하는 노트와 같다).
     */
    private boolean snapshotAtStart(UUID user,UUID job,UUID note) {
        List<JsonNode> documents=repository.documentsAtStart(user,note);
        JsonNode primary=documents.stream().filter(n->n.path("noteId").asString().equals(note.toString())).findFirst().orElse(null);
        if(primary==null) return false;
        String body=primary.path("body").asString();
        if(body.codePointCount(0,body.length())>50000) return false;
        repository.restamp(job,primary.path("noteVersion").asInt(),primary.path("inputRevision").asLong());
        documents.forEach(doc->repository.snapshot(job,user,doc));
        return true;
    }
    @Transactional public boolean heartbeat(Work work) { if(!permitted(work))return false;return repository.heartbeat(work.id(),work.leaseToken()) && repository.lockRuntimeCurrent(work.id()) && gate.stillAllowed(); }
    @Transactional
    public boolean current(Work work) { return current(work,null); }
    @Transactional
    public boolean current(Work work,String policyFingerprint) {
        users.lockById(work.userId()).orElseThrow();
        if(!permitted(work)) { repository.cancelJob(work.id());return false; }
        if(!repository.lockValid(work.userId(),work.id(),work.leaseToken())) return false;
        if(policyFingerprint!=null && !("policy:"+policyFingerprint).equals(work.inputPolicy())) { invalidation.policyChanged(work.userId());return false; }
        if(!repository.inputsCurrent(work.userId(),work.id())) { repository.supersede(work.userId(),work.id(),work.leaseToken());return false; }
        return true;
    }
    @Transactional public void fail(Work work,String reason) {
        users.lockById(work.userId()).orElseThrow();if(!permitted(work)) { repository.cancelJob(work.id());return; }
        if(repository.lockValid(work.userId(),work.id(),work.leaseToken())) repository.finish(work.id(),work.leaseToken(),"failed",reason);
    }
    @Transactional(readOnly=true) public boolean rerequested(UUID user,UUID note) { return repository.rerequested(user,note); }
    @Transactional(readOnly=true) public JsonNode cachedFacts(Work work,String key,UUID note) { return repository.cachedFacts(work.userId(),key,note); }
    @Transactional(readOnly=true) public JsonNode checkpoint(Work work,String key,String hash) { return repository.checkpoint(work.id(),key,hash); }
    @Transactional public void reserveAttempt(Work work,String key,String operation,JsonNode request) {
        users.lockById(work.userId()).orElseThrow();
        if(!permitted(work) || !repository.lockValid(work.userId(),work.id(),work.leaseToken()) || !repository.inputsCurrent(work.userId(),work.id())) throw new LeaseLostException();
        if(!repository.lockRuntimeCurrent(work.id()) || !gate.stillAllowed())throw new LeaseLostException();
        if(!repository.reserve(UUID.fromString(request.path("context").path("stageExecutionId").asString()),work.userId(),work.id(),key,operation,AiResponseValidator.hash(request.toString())))
            throw new com.example.capstone.analysis.client.AiCallException(com.example.capstone.analysis.client.AiCallException.Reason.UNAVAILABLE);
    }
    @Transactional public void checkpoint(Work work,String key,String operation,JsonNode request,AiHttpClient.CallResult result) {
        users.lockById(work.userId()).orElseThrow();
        if(!permitted(work) || !repository.lockValid(work.userId(),work.id(),work.leaseToken()) || !repository.inputsCurrent(work.userId(),work.id())) throw new LeaseLostException();
        if(!repository.lockRuntimeCurrent(work.id()) || !gate.stillAllowed())throw new LeaseLostException();
        repository.checkpoint(UUID.fromString(request.path("context").path("stageExecutionId").asString()),work.userId(),work.id(),key,operation,
                AiResponseValidator.hash(request.toString()),result.body(),result.attempts(),result.durationMs());
        if(!repository.lockValid(work.userId(),work.id(),work.leaseToken())) throw new LeaseLostException();
    }
    /**
     * 일반 결과(공유 키워드 경로, 새 결론 추천)를 게시하고 작업을 완료로 닫는다. 작업을 게시했으면 true, 대체·취소돼 게시하지 않았으면 false다.
     * 같은 트랜잭션에서 그 노트의 더 오래된 작업의 대기 중인 추천 실행을 skipped·SUPERSEDED로 닫고, 비슷한 개념 추천이 노트 소유자에게 켜져 있으면
     * 이 작업의 추천 실행을 대기로 만든다(docs #69 "추천 실행 줄"). 완료와 대기 행이 함께 커밋되므로 앱은 "완료인데 진행 상태 없음"을 보지 않는다.
     * 비슷한 개념 카드는 추천 전용 worker가 따로 게시한다(AnalogyRunService.finish).
     * 연결형 카드(docs #92)도 같은 방식이다. 같은 노트의 더 오래된 대기 실행을 닫고, link_cards가 노트 소유자에게 켜져 있고 카드를 저장할 쪽이 있으면 이 작업의 실행을 대기로 만든다.
     * 알림의 다른 뜻 판정(docs #77)도 같은 트랜잭션에서 그 노트의 판정 실행을 대기로 만든다. 판정 사용 설정이 꺼져 있으면 설정만 보고 DB를 보지 않으며,
     * 켜져 있으면 reminder 플래그를 읽어 켜진 계정일 때만 노트당 한 행을 UPSERT한다(ReminderSenseQueue). 판정은 판정 전용 worker가 따로 받는다.
     */
    @Transactional public boolean complete(Work work,com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput output) {
        users.lockById(work.userId()).orElseThrow();
        if(!repository.lockValid(work.userId(),work.id(),work.leaseToken())) throw new LeaseLostException();
        if(!repository.inputsCurrent(work.userId(),work.id())) { repository.supersede(work.userId(),work.id(),work.leaseToken());return false; }
        if(!permitted(work)) { repository.cancelJob(work.id());return false; }
        results.publish(work,output);
        if(!permitted(work) || !repository.inputsCurrent(work.userId(),work.id())) throw new LeaseLostException();
        if(!repository.lockRuntimeCurrent(work.id()) || !gate.stillAllowed())throw new LeaseLostException();
        if(!output.graphItems().isEmpty()) repository.advanceGraph(work.userId());
        invalidation.newerAnalysisSucceeded(work.userId(),work.noteId(),work.id());
        if(!repository.finish(work.id(),work.leaseToken(),"succeeded",null)) throw new LeaseLostException();
        repository.succeeded(work.userId(),work.noteId());
        externalKnowledge.enqueue(work.userId(),work.id(),work.noteId());
        analogyRuns.supersedeQueued(work.userId(),work.noteId(),work.id());
        if(features.analogyEnabled(work.userId())) analogyRuns.enqueue(work.id(),work.userId());
        linkRuns.supersedeQueued(work.userId(),work.noteId(),work.id());
        if(linkPublishers.getIfAvailable()!=null && linkCards.enabled(work.userId())) linkRuns.enqueue(work.id(),work.userId());
        reminderSense.enqueue(work.userId(),work.noteId(),work.id());
        return true;
    }
    @Transactional public void retireDisabled(Work work) {
        users.lockById(work.userId()).orElseThrow();
        if(!repository.runtimeCurrent(work.id()))repository.cancelJob(work.id());
    }
    @Transactional public void expire() { repository.expire(); }
    @Transactional public void cancelActive() {
        var affected=new java.util.TreeSet<UUID>(repository.activeUsers());affected.addAll(repository.rerequestedUsers());
        for(UUID user:affected) { if(users.lockById(user).isPresent()) repository.cancelUser(user); }
    }
    private boolean permitted(Work work) { return gate.allowed() && repository.runtimeCurrent(work.id()) && (!work.inputPolicy().startsWith("policy:") || configuration.configured()); }
    public static final class LeaseLostException extends RuntimeException { public LeaseLostException() { super("Analysis lease or input changed"); } }
}
