package com.example.capstone.conversion.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.config.HandwritingProperties;
import com.example.capstone.conversion.repository.ConversionRepository;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 필기 변환 작업의 DB 쪽 단계(#238, docs #73). 실행 자리({@code HandwritingWorker})가 트랜잭션 밖의 쪽 호출 사이사이에 부른다.
 * 작업 행 잠금 순서는 글자 층 변환과 같다(사용자 → 원본 → 작업). 끝내는 길은 {@link ConversionRepository}의 정산을 거친다.
 */
@Service
public class HandwritingConversionService {
    private final ConversionRepository db;private final AppUserRepository users;private final ConversionService conversions;private final ConversionUsageService usage;
    private final ConversionProperties config;private final ConversionWire wire;private final ObjectMapper mapper;private final TransactionTemplate tx;
    public HandwritingConversionService(ConversionRepository db,AppUserRepository users,ConversionService conversions,ConversionUsageService usage,ConversionProperties config,
            ConversionWire wire,ObjectMapper mapper,PlatformTransactionManager transactions) {
        this.db=db;this.users=users;this.conversions=conversions;this.usage=usage;this.config=config;this.wire=wire;this.mapper=mapper;tx=new TransactionTemplate(transactions);
    }

    /**
     * 이번 시도에 필요한 값. 원본의 저장 키와 해시는 BE 안에서만 쓰고 AI 요청에 싣지 않는다.
     * aiAttempt는 AI 요청의 attemptId로만 쓰는 값이다. 공개 결과의 attemptId(attempt)와 달라 공개 응답과 AI 로그가 서로 이어지지 않는다.
     */
    public record Attempt(UUID job,UUID user,UUID attempt,UUID aiAttempt,UUID trace,int conversionRevision,int pageCount,String mediaType,UUID objectKey,String contentSha256,long byteSize,Instant deadline,int number) {
        @Override public String toString() { return "HandwritingAttempt[job="+job+", attempt="+attempt+", pages="+pageCount+"]"; }
    }

    /** 필기 작업 하나를 꺼낸다. 필기 변환이 갖춰지지 않은 서버는 DB를 보지 않고 null이다. */
    @Transactional public JsonNode claim(UUID lease) {
        if(!conversions.handwritingReady())return null;
        return db.claimHandwriting(lease,HandwritingProperties.BASE_SECONDS,HandwritingProperties.PAGE_SECONDS);
    }

    @Transactional public Attempt attempt(UUID user,UUID job,UUID lease,UUID attempt) {
        users.lockById(user).orElseThrow(ConversionService.Lost::new);
        var initial=db.job(user,job,false);if(initial==null)throw new ConversionService.Lost();
        var f=db.file(user,UUID.fromString(initial.path("file_id").asString()),true);
        var j=db.job(user,job,true);
        if(!conversions.handwritingConfigured() || f==null || !f.path("deleted_at").isNull() || !db.valid(j,lease) || !j.path("handwritten").asBoolean(false)
                || !HandwritingProperties.ENGINE_REVISION.equals(j.path("engine_revision").asString()) || j.path("trace_id").isNull() || !db.reserveHandwriting(job,lease,attempt))throw new ConversionService.Lost();
        return new Attempt(job,user,attempt,UUID.randomUUID(),UUID.fromString(j.path("trace_id").asString()),j.path("conversion_revision").asInt(),f.path("page_count").asInt(),f.path("media_type").asString(),
                UUID.fromString(f.path("object_key").asString()),f.path("content_sha256").asString(),f.path("byte_size").asLong(),Instant.parse(j.path("deadline").asString()),j.path("attempt").asInt()+1);
    }

    /** 임대를 늘리고 작업이 아직 이 시도의 것인지 본다. 사용자가 취소했거나 원본이 지워져 작업이 끝났으면 false다. */
    @Transactional public boolean heartbeat(UUID job,UUID lease) { return conversions.handwritingConfigured() && db.heartbeat(job,lease); }

    /** 쪽 사이마다 부른다. 임대를 늘리고 지금의 마감을 돌려준다. 취소되었거나 작업이 이 임대의 것이 아니면 null이다. */
    @Transactional public Instant extend(UUID job,UUID lease) { return conversions.handwritingConfigured()?db.extend(job,lease):null; }

    @Transactional public void progress(UUID job,UUID lease,int finished) { db.progress(job,lease,finished); }

    public enum Call { SEND, JOB_LIMIT, BUDGET }
    /**
     * 쪽 호출 하나를 보내기 직전에 부른다. 트랜잭션 하나(DB 연결 하나)에서 작업의 호출 수와 서버의 이번 달 지출을 함께 올린다.
     * 둘 중 하나라도 올릴 수 없으면 둘 다 올리지 않는다(어긋나는 순서가 없다).
     * <ul>
     *   <li>JOB_LIMIT: 작업 하나의 상한(CAPSTONE_CONVERSION_BUDGET_MICROUNITS ÷ 쪽당 추정 비용)을 넘게 됨. 임대를 잃었을 때도 이 값이다.</li>
     *   <li>BUDGET: 서버 전체의 이번 달 예산을 넘게 됨.</li>
     * </ul>
     * 둘 다 그 쪽과 남은 쪽은 UNAVAILABLE이다. 작업 하나의 상한은 rules.md "비용"의 "작업 하나의 상한"이라 시도를 건너 센다
     * (작업의 costMicrounits도 그 작업이 보낸 호출 수 전부로 센다). 그래서 서버가 다시 시작되어 둘째 시도가 처음 쪽부터 다시 보내면
     * 상한이 쪽당 추정 비용의 120배(60쪽 × 쪽마다 두 번)여도 뒤쪽 쪽이 UNAVAILABLE로 끝날 수 있다. 계약대로 둔 동작이다.
     */
    public Call reserveCall(UUID job,UUID lease) {
        long cost=config.handwritingPageCostMicrounits(),budget=config.handwritingMonthlyBudgetMicrounits();if(cost<1 || budget<1)return Call.BUDGET;
        long max=config.budgetMicrounits()/cost;LocalDate period=usage.currentPeriod();
        return tx.execute(status->{
            if(db.addPageCall(job,lease,max)<0)return Call.JOB_LIMIT;
            if(!db.spend(period,cost,budget)) { status.setRollbackOnly();return Call.BUDGET; }
            return Call.SEND;
        });
    }

    /**
     * 시도의 결과를 반영해 끝낸다. draft가 있으면 식별자와 비용(작업이 보낸 호출 수 × 쪽당 추정 비용)을 채워 글자 층 결과와 같은 검사(ConversionWire.validate)를 거친 뒤 저장한다.
     * 검사에 맞지 않으면 결과 없이 INVALID_OUTPUT이다. 원본이 지워졌거나 서버가 필기 변환을 받지 않게 되었으면 취소로 바꾼다. 어느 길이든 정산을 거친다.
     */
    @Transactional public void finish(Attempt attempt,UUID lease,ObjectNode draft,String failure,Long inputTokens,Long outputTokens,JsonNode revisions) {
        UUID user=attempt.user(),job=attempt.job();
        users.lockById(user).orElseThrow(ConversionService.Lost::new);
        var initial=db.job(user,job,false);if(initial==null)return;
        var f=db.file(user,UUID.fromString(initial.path("file_id").asString()),true);var j=db.job(user,job,true);
        if(!db.valid(j,lease))return;
        if(!conversions.handwritingConfigured() || f==null || !f.path("deleted_at").isNull() || (!Instant.parse(f.path("expires_at").asString()).isAfter(Instant.now()) && !db.retained(user,fileId(f)))) { db.cancel(user,job);return; }
        if(!j.path("attempt_id").asString().equals(attempt.attempt().toString()) || j.path("conversion_revision").asInt()!=attempt.conversionRevision())throw new ConversionService.Lost();
        JsonNode response=null;String error=failure;
        if(draft!=null) {
            var request=mapper.createObjectNode().put("contractRevision",ConversionWire.REVISION).put("jobId",job.toString()).put("attemptId",attempt.attempt().toString())
                    .put("ownerId",user.toString()).put("conversionRevision",attempt.conversionRevision());
            request.putObject("source").put("contentSha256",f.path("content_sha256").asString()).put("pageCount",f.path("page_count").asInt());
            request.putObject("limits").put("maxCostMicrounits",config.budgetMicrounits());
            var result=mapper.createObjectNode();
            for(String key:new String[]{"contractRevision","jobId","attemptId","ownerId","conversionRevision"})result.set(key,request.path(key));
            result.put("sourceSha256",f.path("content_sha256").asString()).put("resultRevision",1).put("engineRevision",HandwritingProperties.ENGINE_REVISION);
            result.setAll(draft);
            result.put("costMicrounits",j.path("page_calls").asLong()*config.handwritingPageCostMicrounits());
            try { response=wire.validate(mapper.writeValueAsBytes(result),request,HandwritingProperties.ENGINE_REVISION);error=null; }
            catch(ConversionWire.InvalidOutput invalid) { response=null;error="INVALID_OUTPUT"; }
        }
        if(response==null && error==null)error="CONVERSION_FAILED";
        db.finishHandwriting(job,lease,response,error,ConversionService.countedPages(response),inputTokens,outputTokens,revisions);
    }
    private static UUID fileId(JsonNode file) { return UUID.fromString(file.path("id").asString()); }
}
