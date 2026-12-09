package com.example.capstone.analysis.service;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.config.AiFeatureGate;
import com.example.capstone.analysis.config.LinkCardProperties;
import com.example.capstone.analysis.domain.LinkCard;
import com.example.capstone.analysis.repository.AnalogyRunRepository;
import com.example.capstone.analysis.repository.AnalysisWorkRepository;
import com.example.capstone.analysis.repository.LinkRecommendationRepository;
import com.example.capstone.analysis.repository.LinkRunRepository;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 연결형 카드 실행(analysis_link_run)의 선점·살아 있다는 표시·게시(docs #92). 실행은 이미 완료된 분석 작업 하나에 딸리고 모든 조회·쓰기는 그 실행의 user_id 범위다.
 * 낡은 실행의 판정(그 노트의 더 새 작업의 성공, 요청 노트의 수정·삭제)은 비슷한 개념과 같은 것(AnalogyRunRepository.stale)을 쓴다.
 * 카드는 {@link #finish}의 한 트랜잭션에서 사용자 행과 실행 행을 잠근 뒤 낡았는지와 두 노트 본문이 흐름이 읽은 것과 같은지 다시 보고 LinkCardPublisher로 게시한다.
 * 외부 AI 호출은 이 트랜잭션들 밖(LinkCardFlow)에서 한다.
 */
@Service
public class LinkRunService {
    private static final Logger log=LoggerFactory.getLogger(LinkRunService.class);
    private final LinkRunRepository runs;
    private final AnalogyRunRepository analogyRuns;
    private final AnalysisWorkRepository work;
    private final AppUserRepository users;
    private final FeatureFlagService features;
    private final LinkRecommendationRepository links;
    private final AiFeatureGate gate;
    private final LinkCardProperties properties;
    private final ObjectProvider<LinkCardPublisher> publishers;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;

    public LinkRunService(LinkRunRepository runs,AnalogyRunRepository analogyRuns,AnalysisWorkRepository work,AppUserRepository users,FeatureFlagService features,LinkRecommendationRepository links,AiFeatureGate gate,
            LinkCardProperties properties,ObjectProvider<LinkCardPublisher> publishers,ObjectMapper mapper,TransactionTemplate transaction) {
        this.runs=runs;this.analogyRuns=analogyRuns;this.work=work;this.users=users;this.features=features;this.links=links;this.gate=gate;this.properties=properties;this.publishers=publishers;
        this.mapper=mapper;this.transaction=transaction;
    }

    /** 카드를 저장할 쪽. 아직 없으면(저장소가 붙기 전) null이고, 그동안은 실행을 줄에 넣지도 돌리지도 않는다. */
    public LinkCardPublisher publisher() { return publishers.getIfAvailable(); }

    /**
     * 선점한 실행. skipped가 null이 아니면 선점하면서 바로 닫은 이유다. slots는 이 노트에 더 낼 수 있는 카드 수, used는 오늘 이미 부른 카드 만들기 수다.
     * abandoned는 표시를 잃었거나 서버가 내려가 이 실행자가 더 쓰지 않아야 할 때 켠다.
     */
    public record Claimed(UUID jobId,UUID userId,UUID noteId,long graphRevision,UUID token,String skipped,int slots,int used,AtomicBoolean abandoned) {
        public void abandon() { abandoned.set(true); }
        public boolean lost() { return abandoned.get(); }
    }
    /** 이 실행자가 표시를 잃었다. 아무것도 적지 않고 멈춘다. */
    public static final class LeaseLostException extends RuntimeException {
        public LeaseLostException() { super("Link card run lease lost",null,false,false); }
    }
    private static final class PublishException extends RuntimeException {
        PublishException(RuntimeException cause) { super("Link cards were not stored",cause); }
    }

    /**
     * 가장 오래된 대기 실행을 선점한다(일반 분석과 비슷한 개념이 먼저다). 선점할 것이 없으면 null이다. 선점한 실행이 낡았으면 SUPERSEDED, 플래그가 노트 소유자에게
     * 꺼졌으면 DISABLED, 오늘 카드 만들기 한도를 다 썼으면 DAILY_LIMIT, 이 노트의 답 대기 카드가 이미 찼으면 CARD_LIMIT으로 바로 닫는다(skipped).
     */
    @Transactional
    public Claimed claim() {
        UUID token=UUID.randomUUID();
        JsonNode row=runs.claim(token,properties.requeues());
        if(row==null) return null;
        UUID job=UUID.fromString(row.path("jobId").asString()),user=UUID.fromString(row.path("userId").asString()),note=UUID.fromString(row.path("noteId").asString());
        int used=runs.usedToday(user),slots=properties.cards()-links.openCount(user,note);
        String skipped=null;
        if(analogyRuns.stale(job,user)) skipped=AnalogyStop.SUPERSEDED;
        else if(!features.linkCardsEnabled(user)) skipped="DISABLED";
        else if(used>=properties.daily()) skipped="DAILY_LIMIT";
        else if(slots<=0) skipped="CARD_LIMIT";
        if(skipped!=null) runs.skip(job,user,token,skipped);
        return new Claimed(job,user,note,row.path("graphRevision").asLong(),token,skipped,Math.max(0,slots),used,new AtomicBoolean(skipped!=null));
    }
    /** 선점한 실행을 돌리지 않고 닫는다(AI가 이 기능을 꺼 두었을 때 AI_UNAVAILABLE). */
    @Transactional public boolean skip(Claimed run,String reason) { return runs.skip(run.jobId(),run.userId(),run.token(),reason); }
    @Transactional public boolean heartbeat(Claimed run) { return runs.heartbeat(run.jobId(),run.userId(),run.token()); }
    /** 종료할 때 놓은 실행을 대기로 되돌린다(되돌린 횟수는 올리지 않는다). */
    @Transactional public boolean release(Claimed run) { return runs.requeue(run.jobId(),run.userId(),run.token()); }
    /** AI 사용이 꺼졌을 때 대기 중인 실행과 표시가 끊긴 실행 중 행을 모두 skipped·AI_UNAVAILABLE로 닫는다. */
    @Transactional public int skipQueued() { return runs.skipQueued("AI_UNAVAILABLE"); }
    @Transactional(readOnly=true) public boolean stale(Claimed run) { return analogyRuns.stale(run.jobId(),run.userId()); }
    @Transactional(readOnly=true) public boolean analysisRunning() { return analogyRuns.analysisRunning(); }
    /** 카드 만들기를 부르기 직전에 호출 수를 센다. 표시를 잃었으면 LeaseLostException이다. */
    @Transactional public void countAttempt(Claimed run) { if(!runs.countAttempt(run.jobId(),run.userId(),run.token())) throw new LeaseLostException(); }
    /**
     * 후보에서 뺄 쌍 지문: 이해함·알고 있던 내용으로 답한 쌍(저장할 쪽의 answeredPairFingerprints)과, 근거가 살아 있는 답 대기 카드의 쌍(rules.md 4단계).
     * 문장 id는 노트·키워드·text로 정해지므로 근거가 살아 있는 답 대기 카드와 지문이 같으면 basisHash도 같다.
     */
    public java.util.Set<String> excludedPairs(UUID user) {
        var publisher=publisher();var out=new java.util.HashSet<String>();
        if(publisher!=null) out.addAll(publisher.answeredPairFingerprints(user));
        out.addAll(transaction.execute(status->runs.openPairFingerprints(user)));
        return out;
    }

    /**
     * 끝난 흐름의 모양. cards는 확인을 통과한 카드, heldReasons는 보류 이유 코드별 수, read는 흐름이 읽은 노트 본문의 SHA-256(노트 id마다)이다.
     */
    public record Finished(String status,String reason,int sentences,int candidates,int useful,List<LinkCard> cards,int held,int known,Map<String,Integer> heldReasons,
            Long inputTokens,Long outputTokens,Map<UUID,String> read) {
        public Finished { cards=List.copyOf(cards);heldReasons=Map.copyOf(heldReasons);read=Map.copyOf(read); }
    }
    /**
     * 카드를 게시하고 실행을 끝난 상태로 닫는다(작업의 일반 결과와 따로 커밋). 표시를 잃었으면 아무것도 쓰지 않고 LeaseLostException이다.
     * 카드 저장이 실패하면 그 트랜잭션은 통째로 되돌아가므로 새 트랜잭션에서 카드 없이 failed·INTERNAL로 닫는다.
     */
    public void finish(Claimed run,Finished outcome) {
        try { transaction.executeWithoutResult(status->close(run,outcome,true)); }
        catch(PublishException failed) {
            log.warn("연결형 카드를 저장하지 못해 카드 없이 실행을 닫는다: {} job={}",failed.getCause().getClass().getName(),run.jobId());
            transaction.executeWithoutResult(status->close(run,outcome,false));
        }
    }
    private void close(Claimed run,Finished outcome,boolean withCards) {
        // 분석 작업의 게시와 같은 순서로 사용자 행을 먼저 잠근다.
        if(users.lockById(run.userId()).isEmpty() || !runs.lockLive(run.jobId(),run.userId(),run.token())) throw new LeaseLostException();
        String status=outcome.status(),reason=outcome.reason();List<LinkCard> cards=outcome.cards();
        boolean skipped="skipped".equals(status);
        if(!skipped && analogyRuns.stale(run.jobId(),run.userId())) { status="partial";reason=AnalogyStop.SUPERSEDED;cards=List.of(); }
        else if(!skipped && !withCards) { status="failed";reason="INTERNAL";cards=List.of(); }
        if(!cards.isEmpty()) {
            // 흐름이 읽은 뒤 고쳐지거나 지워진 노트의 카드를 뺀다. 노트 수정도 사용자 행을 먼저 잠그므로 이 대조 뒤에는 바뀌지 않는다.
            var ids=new HashSet<UUID>();cards.forEach(card->{ ids.add(card.a().noteId());ids.add(card.b().noteId()); });
            Map<UUID,String> now=analogyRuns.bodies(run.userId(),ids),read=outcome.read();
            cards=cards.stream().filter(card->same(now,read,card.a().noteId()) && same(now,read,card.b().noteId())).toList();
        }
        LinkCardPublisher publisher=publisher();
        if(!cards.isEmpty()) {
            work.lockRuntime();
            if(!gate.stillAllowed() || publisher==null) { status="failed";reason="UNAVAILABLE";cards=List.of(); }
            else try { publisher.publish(run.userId(),run.jobId(),cards); }
            catch(RuntimeException failure) { throw new PublishException(failure); }
        }
        if(("completed".equals(status)) && reason!=null) reason=null;
        runs.close(run.jobId(),run.userId(),run.token(),status,reason,outcome.sentences(),outcome.candidates(),outcome.useful(),cards.size(),outcome.held(),outcome.known(),
                mapper.writeValueAsString(outcome.heldReasons()),outcome.inputTokens(),outcome.outputTokens());
    }
    private static boolean same(Map<UUID,String> now,Map<UUID,String> read,UUID note) { return now.containsKey(note) && now.get(note).equals(read.get(note)); }
}
