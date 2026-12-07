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
    private final AnalysisWorkRepository repository;
    private final com.example.capstone.analysis.config.AiFeatureGate gate;
    private final com.example.capstone.analysis.config.AiPipelineConfiguration configuration;
    private final AppUserRepository users;
    private final AnalysisInvalidationService invalidation;
    private final com.example.capstone.analysis.repository.AnalysisResultRepository results;
    private final ExternalKnowledgeService externalKnowledge;
    private final com.example.capstone.analysis.repository.AnalogyResultRepository analogies;
    public AnalysisWorkService(AnalysisWorkRepository repository,AppUserRepository users,com.example.capstone.analysis.repository.AnalysisResultRepository results,AnalysisInvalidationService invalidation,com.example.capstone.analysis.config.AiFeatureGate gate,com.example.capstone.analysis.config.AiPipelineConfiguration configuration,ExternalKnowledgeService externalKnowledge,com.example.capstone.analysis.repository.AnalogyResultRepository analogies) { this.repository=repository;this.users=users;this.results=results;this.invalidation=invalidation;this.gate=gate;this.configuration=configuration;this.externalKnowledge=externalKnowledge;this.analogies=analogies; }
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
    private JsonNode enqueue(UUID user,UUID note,String extractor,boolean explicit) {
        repository.retireUnresumable(user,note);
        JsonNode active=repository.active(user,note); if(active!=null) return active;
        List<JsonNode> documents=repository.documents(user,note);
        JsonNode primary=documents.stream().filter(n->n.path("noteId").asString().equals(note.toString())).findFirst()
                .orElseThrow(()->new ApiException(ErrorCode.NOT_FOUND,"삭제된 노트입니다"));
        String body=primary.path("body").asString();
        if(body.codePointCount(0,body.length())>50000) throw new ApiException(ErrorCode.VALIDATION_FAILED,"분석할 노트는 50,000자 이하여야 합니다.");
        repository.lockRuntime();
        if(!gate.stillAllowed())throw new ApiException(ErrorCode.AI_UNAVAILABLE,"AI 분석은 아직 사용할 수 없습니다.",java.util.Map.of("reason","MISCONFIGURED"));
        UUID job=UUID.randomUUID();
        repository.create(job,user,note,primary.path("noteVersion").asInt(),primary.path("inputRevision").asLong(),Instant.now().plusSeconds(900),extractor,explicit);
        documents.forEach(doc->repository.snapshot(job,user,doc)); return repository.job(user,job);
    }
    @Transactional
    public Work claim() {
        if(!gate.allowed()) { cancelActive();return null; }
        UUID token=UUID.randomUUID(); JsonNode job=repository.claim(token); if(job==null) return null;
        UUID id=UUID.fromString(job.path("id").asString()),user=UUID.fromString(job.path("user_id").asString());
        if(!repository.lockRuntimeCurrent(id) || !gate.stillAllowed()) { repository.cancelJob(id);return null; }
        return new Work(id,user,UUID.fromString(job.path("note_id").asString()),token,job.path("graph_revision").asLong(),
                Instant.parse(job.path("deadline").asString()),repository.snapshots(user,id),job.path("extractor").asString());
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
    /** 작업의 결과를 게시하고 작업을 끝낸다. 게시했으면 true, 대체·취소돼 게시하지 않았으면 false다. 비슷한 개념 카드는 {@link #publishAnalogies}로 따로 붙인다. */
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
        return true;
    }
    /*
     * 비슷한 개념 추천(docs #55)은 작업을 게시한 뒤에 돈다. 분석 시간에 흐름 시간(AI 호출 여러 번)이 더해지지 않게 하기 위해서다.
     * 끝난 작업에는 lease가 없으므로 아래 셋은 lease 대신 게시한 작업이 그대로인지(입력 노트가 바뀌지 않았고, 더 새 분석이 앞 결과를 밀어내지 않았는지)를 본다.
     */
    /** 게시한 작업의 입력이 그대로인지. 아니면 흐름은 대체된 것으로 멈춘다. */
    @Transactional public boolean analogyCurrent(Work work) {
        users.lockById(work.userId()).orElseThrow();
        return permitted(work) && repository.publishedCurrent(work.userId(),work.id());
    }
    @Transactional public void reserveAnalogyAttempt(Work work,String key,String operation,JsonNode request) {
        if(!analogyCurrent(work) || !repository.lockRuntimeCurrent(work.id()) || !gate.stillAllowed()) throw new LeaseLostException();
        if(!repository.reserve(UUID.fromString(request.path("context").path("stageExecutionId").asString()),work.userId(),work.id(),key,operation,AiResponseValidator.hash(request.toString())))
            throw new com.example.capstone.analysis.client.AiCallException(com.example.capstone.analysis.client.AiCallException.Reason.UNAVAILABLE);
    }
    @Transactional public void analogyCheckpoint(Work work,String key,String operation,JsonNode request,AiHttpClient.CallResult result) {
        if(!analogyCurrent(work) || !repository.lockRuntimeCurrent(work.id()) || !gate.stillAllowed()) throw new LeaseLostException();
        repository.checkpoint(UUID.fromString(request.path("context").path("stageExecutionId").asString()),work.userId(),work.id(),key,operation,
                AiResponseValidator.hash(request.toString()),result.body(),result.attempts(),result.durationMs());
    }
    /**
     * 게시한 작업에 비슷한 개념 카드를 붙인다. 붙였으면 true, 작업이 그새 대체·취소됐으면 false다.
     * 카드 저장이 실패하면 예외가 나가고 이 트랜잭션(카드)만 되돌아간다. 작업의 결과는 이미 따로 커밋했다.
     */
    @Transactional public boolean publishAnalogies(Work work,List<com.example.capstone.analysis.domain.AnalogyCard> cards) {
        if(!analogyCurrent(work) || !repository.lockRuntimeCurrent(work.id()) || !gate.stillAllowed()) return false;
        analogies.publish(work,cards);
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
