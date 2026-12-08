package com.example.capstone.analysis.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.config.AiFeatureGate;
import com.example.capstone.analysis.config.AnalogyProperties;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.repository.AnalogyRunRepository;
import com.example.capstone.analysis.repository.AnalysisWorkRepository;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 추천 실행(analysis_analogy_run)의 선점·살아 있다는 표시·AI 호출 단계 기록·카드 게시(docs #69, api/rules.md "추천 실행 줄").
 * 실행은 이미 완료된 분석 작업 하나에 딸린다. AI 호출의 단계 기록(analysis_stage)과 멱등 키는 그 작업의 것을 그대로 쓰고,
 * 소유 확인은 작업의 lease 대신 실행의 lease(lease_token·lease_until)로 한다. 모든 조회·쓰기는 그 실행의 user_id 범위다.
 * <p>
 * 낡은 결과 버리기: 카드는 {@link #finish}의 한 트랜잭션에서 사용자 행을 잠그고(분석 작업의 게시와 노트 수정도 같은 잠금을 먼저 잡는다) 실행 행을 잠근 뒤,
 * 그 노트의 더 새 작업이 성공했는지, 요청 노트가 그 작업을 분석한 뒤 고쳐졌는지 보고, 카드의 두 노트 본문이 흐름이 읽은 것과 같은지 다시 대조해 게시한다.
 * 새 작업의 완료나 노트 수정이 먼저 커밋됐으면 이 확인이 그것을 보고 카드를 버리고, 카드 게시가 먼저 커밋됐으면 그것들은 그 뒤에 일어난다.
 * 그래서 낡은 카드가 새 분석의 완료나 노트 수정 뒤에 붙지 않는다. AI 호출의 단계 기록도 사용자 행을 먼저 잠가 분석 초기화·탈퇴(사용자 → 단계 → 작업)와 순서가 같다.
 * 흐름의 시간이 다 돼 카드 없이 끝난 실행은 같은 트랜잭션에서 닫는 대신 한 번 대기로 되돌린다(docs #85).
 * <p>
 * 실행 앞 색인(docs #85): 추천 worker는 선점하기 전에 {@link #front}으로 줄의 맨 앞 계정의 대기 실행에 닫기 규칙(DISABLED·SUPERSEDED)을 적용하고,
 * 그 계정의 대기 노트가 모두 색인되면 {@link #claim(UUID)}로 그 계정의 가장 오래된 실행을 선점한다.
 */
@Service
public class AnalogyRunService {
    private static final Logger log=LoggerFactory.getLogger(AnalogyRunService.class);
    private final AnalogyRunRepository runs;
    private final AnalysisWorkRepository work;
    private final AnalogyResultRepository analogies;
    private final AppUserRepository users;
    private final FeatureFlagService features;
    private final AiFeatureGate gate;
    private final AnalogyProperties properties;
    private final TransactionTemplate transaction;

    public AnalogyRunService(AnalogyRunRepository runs,AnalysisWorkRepository work,AnalogyResultRepository analogies,AppUserRepository users,FeatureFlagService features,
            AiFeatureGate gate,AnalogyProperties properties,TransactionTemplate transaction) {
        this.runs=runs;this.work=work;this.analogies=analogies;this.users=users;this.features=features;this.gate=gate;this.properties=properties;this.transaction=transaction;
    }

    /**
     * 선점한 실행. work는 그 분석 작업이고 leaseToken 자리에 실행의 토큰을 담는다(deadline은 없다). skipped가 null이 아니면 선점하면서 바로 닫은 이유다.
     * abandoned는 표시를 잃었거나 서버가 내려가 이 실행자가 더 쓰지 않아야 할 때 켠다(흐름은 다음 확인에서 멈추고 아무것도 적지 않는다).
     */
    public record Claimed(Work work,UUID token,String skipped,AtomicBoolean abandoned) {
        public UUID jobId() { return work.id(); }
        public UUID userId() { return work.userId(); }
        public void abandon() { abandoned.set(true); }
        public boolean lost() { return abandoned.get(); }
    }
    /** 이 실행자가 표시를 잃었다. 아무것도 적지 않고 멈춘다(다음 선점이 대기로 되돌려 이어 돈다). */
    public static final class LeaseLostException extends RuntimeException {
        public LeaseLostException() { super("Analogy run lease lost",null,false,false); }
    }
    /** 카드 저장 실패. 그 트랜잭션은 통째로 되돌렸으므로 카드 없이 failed·INTERNAL로 다시 적는다. */
    public static final class AnalogyPublishException extends RuntimeException {
        public AnalogyPublishException(RuntimeException cause) { super("Analogy cards were not stored",cause); }
    }

    /**
     * 가장 오래된 대기 실행을 선점한다(표시가 끊긴 실행 중 행의 복구를 먼저 한다). 선점할 것이 없으면 null이다.
     * 그 노트의 더 새 작업이 이미 성공했거나 요청 노트가 지워졌거나 그 작업을 분석한 뒤 고쳐졌으면 skipped·SUPERSEDED,
     * 플래그가 노트 소유자에게 꺼졌으면 skipped·DISABLED로 바로 닫는다.
     */
    @Transactional
    public Claimed claim() { return claim(null); }
    /** {@link #claim()}과 같되, owner가 있으면 가장 오래된 대기 실행이 그 사용자의 것일 때만 선점한다(그 사용자의 대기 노트를 모두 색인한 뒤). */
    @Transactional
    public Claimed claim(UUID owner) {
        UUID token=UUID.randomUUID();
        JsonNode row=runs.claim(token,properties.requeues(),owner);
        if(row==null) return null;
        UUID job=UUID.fromString(row.path("jobId").asString()),user=UUID.fromString(row.path("userId").asString()),note=UUID.fromString(row.path("noteId").asString());
        Work claimed=new Work(job,user,note,token,row.path("graphRevision").asLong(),null,List.of(),row.path("extractor").asString());
        String skipped=null;
        if(runs.stale(job,user)) skipped=AnalogyStop.SUPERSEDED;
        else if(!features.analogyEnabled(user)) skipped="DISABLED";
        if(skipped!=null) { runs.skip(job,user,token,skipped);return new Claimed(claimed,token,skipped,new AtomicBoolean(true)); }
        claimed=new Work(job,user,note,token,claimed.graphRevision(),null,work.snapshots(user,job),claimed.inputPolicy());
        return new Claimed(claimed,token,null,new AtomicBoolean());
    }
    /** 줄의 맨 앞 계정(가장 오래된 대기 실행의 사용자, 대기 실행이 없으면 null)과, 그 앞에서 닫은 대기 실행이 있었는가. */
    public record Front(UUID user,boolean closed) { }
    /**
     * 추천 worker가 실행에 앞서 색인하기 전(AI 호출 하나를 보내기 전마다)에 줄의 맨 앞 계정의 대기 실행에 닫기 규칙을 적용하고 그 계정을 준다(docs #85).
     * 기능이 그 계정에 꺼졌으면 대기 실행을 모두 skipped·DISABLED로, 아니면 낡은 실행(선점 때와 같은 판정)을 skipped·SUPERSEDED로 닫는다.
     * 닫은 실행의 노트는 기다리지 않는다. 닫아서 맨 앞 계정이 바뀌면 새 맨 앞 계정에 다시 적용한다(몇 번까지만, 남은 것은 다음 차례와 선점이 본다).
     */
    @Transactional
    public Front front() {
        boolean closed=false;
        for(int round=0;round<FRONT_ROUNDS;round++) {
            UUID user=runs.head();
            if(user==null) return new Front(null,closed);
            int count=features.analogyEnabled(user)?runs.closeQueued(user,AnalogyStop.SUPERSEDED,true):runs.closeQueued(user,"DISABLED",false);
            if(count==0) return new Front(user,closed);
            closed=true;
        }
        return new Front(runs.head(),closed);
    }
    /** {@link #front}이 한 번에 닫기 규칙을 적용하는 계정 수의 상한. */
    static final int FRONT_ROUNDS=20;
    @Transactional public boolean heartbeat(Claimed run) { return runs.heartbeat(run.jobId(),run.userId(),run.token()); }
    /** 그 실행의 결과가 낡았는가(더 새 작업의 성공, 요청 노트의 삭제나 수정). */
    @Transactional(readOnly=true) public boolean stale(Claimed run) { return runs.stale(run.jobId(),run.userId()); }
    @Transactional(readOnly=true) public boolean analysisRunning() { return runs.analysisRunning(); }
    /** AI 사용이 꺼졌을 때 대기 중인 실행과 표시가 끊긴 실행 중 행을 모두 skipped·AI_UNAVAILABLE로 닫는다. */
    @Transactional public int skipQueued() { return runs.skipQueued("AI_UNAVAILABLE"); }
    /** 종료할 때 놓은 실행을 대기로 되돌린다(되돌린 횟수는 올리지 않는다). */
    @Transactional public boolean release(Claimed run) { return runs.requeue(run.jobId(),run.userId(),run.token()); }

    /** 같은 요청으로 이미 받은 단계 응답(그 작업의 analysis_stage). */
    @Transactional(readOnly=true) public JsonNode checkpoint(Claimed run,String key,String hash) { return work.checkpoint(run.jobId(),key,hash); }
    /**
     * AI 요청을 보내기 직전(재전송 앞에서도)의 확인과 단계 기록. 사용자 행과 실행의 표시를 잠그고, 결과가 낡았으면(더 새 작업의 성공, 요청 노트의 수정)
     * SUPERSEDED로 멈추며, AI 사용이 꺼졌으면 UNAVAILABLE이다. 단계 기록은 분석 작업 안에서와 같은 행(job_id, stage_key)에 시도를 하나 올린다.
     */
    @Transactional public void reserveAttempt(Claimed run,String key,String operation,JsonNode request) {
        if(users.lockById(run.userId()).isEmpty() || !runs.lockLive(run.jobId(),run.userId(),run.token())) throw new LeaseLostException();
        if(runs.stale(run.jobId(),run.userId())) throw new AnalogyStop(AnalogyStop.SUPERSEDED);
        work.lockRuntime();
        if(!gate.stillAllowed()) throw new AiCallException(AiCallException.Reason.UNAVAILABLE);
        if(!work.reserve(UUID.fromString(request.path("context").path("stageExecutionId").asString()),run.userId(),run.jobId(),key,operation,AiResponseValidator.hash(request.toString())))
            throw new AiCallException(AiCallException.Reason.UNAVAILABLE);
    }
    /** 받은 응답을 그 작업의 단계 기록에 남긴다. 표시를 잃었으면 남기지 않는다. */
    @Transactional public void checkpoint(Claimed run,String key,String operation,JsonNode request,AiHttpClient.CallResult result) {
        if(users.lockById(run.userId()).isEmpty() || !runs.lockLive(run.jobId(),run.userId(),run.token())) throw new LeaseLostException();
        work.checkpoint(UUID.fromString(request.path("context").path("stageExecutionId").asString()),run.userId(),run.jobId(),key,operation,
                AiResponseValidator.hash(request.toString()),result.body(),result.attempts(),result.durationMs());
    }

    /**
     * 끝난 흐름의 모양. cards는 검사를 통과하고 흐름의 게시 직전 대조를 지난 카드다. read는 흐름이 읽은 노트 본문의 SHA-256(노트 id마다)이고
     * 게시하는 트랜잭션이 이것으로 카드의 두 노트를 다시 대조한다. 토큰은 AI가 알려 주지 않았으면 null이다.
     */
    public record Finished(String status,String reason,int queries,int candidates,int attempts,List<AnalogyCard> cards,Long inputTokens,Long outputTokens,
            Instant started,Instant finished,Map<UUID,String> read) {
        public Finished { cards=List.copyOf(cards);read=Map.copyOf(read); }
    }
    /**
     * 카드를 게시하고 실행을 끝난 상태로 닫는다(작업의 일반 결과와 따로 커밋). 표시를 잃었으면 아무것도 쓰지 않고 LeaseLostException이다.
     * 카드 저장이 실패하면 그 트랜잭션은 통째로 되돌아가므로(실패한 native 쿼리는 트랜잭션을 rollback-only로 만든다) 새 트랜잭션에서 카드 없이 failed·INTERNAL로 닫는다.
     */
    public void finish(Claimed run,Finished outcome) {
        try { transaction.executeWithoutResult(status->close(run,outcome,true)); }
        catch(AnalogyPublishException failed) {
            log.warn("비슷한 개념 카드를 저장하지 못해 카드 없이 실행을 닫는다: {} job={}",failed.getCause()==null?failed.getClass().getName():failed.getCause().getClass().getName(),run.jobId());
            transaction.executeWithoutResult(status->close(run,outcome,false));
        }
    }
    private void close(Claimed run,Finished outcome,boolean withCards) {
        // 분석 작업의 게시(AnalysisWorkService.complete)와 같은 순서로 사용자 행을 먼저 잠근다. 두 트랜잭션이 이 잠금에서 한 줄로 선다.
        if(users.lockById(run.userId()).isEmpty() || !runs.lockLive(run.jobId(),run.userId(),run.token())) throw new LeaseLostException();
        String status=outcome.status(),reason=outcome.reason();List<AnalogyCard> cards=outcome.cards();
        boolean skipped="skipped".equals(status);
        if(!skipped && runs.stale(run.jobId(),run.userId())) { status="partial";reason=AnalogyStop.SUPERSEDED;cards=List.of(); }
        else if(!skipped && !withCards) { status="failed";reason="INTERNAL";cards=List.of(); }
        // 흐름의 시간이 다 돼(partial·TIMEOUT) 카드 없이 끝난 실행은 처음 한 번은 닫지 않고 대기로 되돌린다(docs #85). 사용자 잠금을 쥔 이 트랜잭션에서 되돌려야
        // 닫은 뒤 되돌리는 사이에 같은 노트의 새 분석이 완료돼 그 노트의 대기 행이 둘이 되는 일이 없다. 낡은 실행과 표시를 잃은 실행은 위에서 이미 걸렀다.
        if(timedOut(status,reason,cards) && runs.retryTimeout(run.jobId(),run.userId(),run.token(),TIMEOUT_RETRIES)) return;
        if(!cards.isEmpty()) {
            // 흐름의 대조(recheck)와 이 트랜잭션 사이에 고쳐지거나 지워진 노트의 카드를 뺀다. 노트 수정도 사용자 행을 먼저 잠그므로 이 대조 뒤에는 바뀌지 않는다.
            var ids=new java.util.HashSet<UUID>();cards.forEach(card->{ ids.add(card.a().noteId());ids.add(card.b().noteId()); });
            Map<UUID,String> now=runs.bodies(run.userId(),ids),read=outcome.read();
            cards=cards.stream().filter(card->same(now,read,card.a().noteId()) && same(now,read,card.b().noteId())).toList();
        }
        if(!cards.isEmpty()) {
            // 분석 작업의 게시와 같이 비활성화 응답이 이 게시 뒤에 선형화되게 공유 잠금을 얻고 마지막으로 확인한다.
            work.lockRuntime();
            if(!gate.stillAllowed()) { status="failed";reason="UNAVAILABLE";cards=List.of(); }
            else try {
                cards=analogies.selectForPublish(run.work(),cards);
                if(!cards.isEmpty()) analogies.publish(run.work(),cards);
            } catch(RuntimeException failure) { throw new AnalogyPublishException(failure); }
        }
        Instant finished=skipped?outcome.started():outcome.finished();
        runs.close(run.jobId(),run.userId(),run.token(),status,reason,outcome.queries(),outcome.candidates(),outcome.attempts(),cards.size(),
                outcome.inputTokens(),outcome.outputTokens(),outcome.started(),finished);
    }
    /**
     * 시간 초과로 카드 없이 끝났는가. 흐름은 시간이 다 돼 멈추면(흐름의 300초, 실행 전체 상한) partial·TIMEOUT으로 끝내고, 시간이 남았는데 호출 하나가 시간 초과된 것은
     * 오류라 카드가 없으면 failed다(AnalogyFlow.stopped). 그래서 partial·TIMEOUT이고 카드가 없을 때만 되돌린다.
     */
    static boolean timedOut(String status,String reason,List<AnalogyCard> cards) { return "partial".equals(status) && "TIMEOUT".equals(reason) && cards.isEmpty(); }
    /** 시간 초과로 카드 없이 끝난 실행을 대기로 되돌리는 횟수(계약이 BE에 맡긴 시작값 1번). 넘으면 partial·TIMEOUT으로 닫는다. */
    static final int TIMEOUT_RETRIES=1;
    private static boolean same(Map<UUID,String> now,Map<UUID,String> read,UUID note) { return now.containsKey(note) && now.get(note).equals(read.get(note)); }
}
