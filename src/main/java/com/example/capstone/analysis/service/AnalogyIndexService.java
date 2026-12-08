package com.example.capstone.analysis.service;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.client.AiOperation;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.client.AnalogyText;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.config.AnalogyProperties;
import com.example.capstone.analysis.repository.AnalogyMemoRepository;
import com.example.capstone.analysis.repository.AnalogyRunRepository;
import com.example.capstone.analysis.repository.NoteParagraphRepository;
import com.example.capstone.auth.config.DeveloperProperties;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.repository.FeatureFlagRepository;
import com.example.capstone.global.feature.service.FeatureFlagService;

/**
 * 비슷한 개념 추천의 문단 색인. 노트를 AI segmentNoteParagraphs로 나누고 문단의 embeddingText를 createEmbeddings로 임베딩해
 * note_paragraph에 둔다. 본문이 바뀐 노트만 다시 나누고, 글이 그대로인 문단의 임베딩은 다시 만들지 않는다.
 * 추천 worker가 대기 중인 추천 실행의 요청 노트를 실행에 앞서 한 걸음에 AI 호출 하나씩 색인하고({@link #indexAhead}, docs #85), 분석할 작업과 채울 외부 지식이 없을 때
 * 분석 worker가 runIdle로 켜진 계정의 노트를 최근에 고친 것부터 한 번에 AI 호출 하나씩 색인한다. 실행 앞 색인이 기다리지 않은 노트(연속 실패가 상한에 닿은 노트)는
 * 추천 실행의 흐름(AnalogyFlow)이 1단계에서 다시 색인한다. 색인 쓰기는 작업 게시와 따로 커밋한다.
 * 추천용 임베딩 요청은 이 서버에서 한 번에 하나다({@link #embeddingTurn}). 흐름·실행 앞 색인·한가할 때 채우기가 같은 차례를 쓰고, 색인의 두 경로는 차례가 없으면 기다리지 않고 넘긴다.
 */
@Service
public class AnalogyIndexService {
    private static final Logger log=LoggerFactory.getLogger(AnalogyIndexService.class);
    /** 분석 작업의 context에 넣는 값과 같다. */
    public static final String PIPELINE_VERSION="ai-integration-2026-10-30-adopted.1";
    public static final int DIMENSIONS=1024;
    static final int EMBEDDING_ITEMS=32,IDLE_CANDIDATES=20;
    /** 한가할 때 한 번에 지우는 단계 결과 보관 행 수. */
    static final int MEMO_TIDY=500;
    static final Duration CALL_LIMIT=Duration.ofSeconds(130);
    private final AnalogyProperties properties;
    private final NoteParagraphRepository paragraphs;
    private final AnalogyMemoRepository memos;
    private final AnalogyRunRepository runs;
    private final AiHttpClient client;
    private final AiPipelineConfiguration configuration;
    private final FeatureFlagRepository flags;
    private final FeatureFlagService features;
    private final DeveloperProperties developers;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;
    private volatile Ready readiness;
    /** 한가할 때 채우기가 이 시각(System.nanoTime)까지 쉰다. 노트를 저장하면 깨운다. */
    private volatile long restUntil=System.nanoTime();
    /** 한가할 때 채우기가 마지막으로 색인한 사용자. 다음에는 다른 사용자부터 고른다. */
    private volatile UUID lastUser;
    /**
     * 추천용 임베딩 요청의 차례(이 서버에서 하나). AI 서버는 임베딩을 잠금 하나로 하나씩 계산하므로 동시에 보내면 뒤 요청이 AI의 시간 제한에 걸린다.
     * 추천 실행의 흐름은 기다려 얻고(AnalogyFlow), 한가할 때 채우기는 얻지 못하면 그 차례를 넘긴다(분석 worker를 붙잡지 않는다).
     */
    private final java.util.concurrent.Semaphore embeddingTurn=new java.util.concurrent.Semaphore(1);
    private record Ready(boolean ok,long expiresAt) { }
    /** 임베딩할 글. id는 응답의 itemId와 짝을 짓는 값이다. */
    public record Text(String id,String text) { }

    public AnalogyIndexService(AnalogyProperties properties,NoteParagraphRepository paragraphs,AnalogyMemoRepository memos,AnalogyRunRepository runs,AiHttpClient client,
            AiPipelineConfiguration configuration,FeatureFlagRepository flags,FeatureFlagService features,DeveloperProperties developers,
            ObjectMapper mapper,TransactionTemplate transaction) {
        this.properties=properties;this.paragraphs=paragraphs;this.memos=memos;this.runs=runs;this.client=client;this.configuration=configuration;
        this.flags=flags;this.features=features;this.developers=developers;this.mapper=mapper;this.transaction=transaction;
    }

    public String embeddingProfile() { return configuration.profile(AiOperation.EMBEDDINGS); }
    /** 추천용 임베딩 요청의 차례를 waitMillis 안에 얻으면 true다. 얻었으면 {@link #releaseEmbeddingTurn}으로 돌려준다. */
    public boolean embeddingTurn(long waitMillis) {
        try { return embeddingTurn.tryAcquire(Math.max(0,waitMillis),java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt();return false; }
    }
    public void releaseEmbeddingTurn() { embeddingTurn.release(); }

    /**
     * AI readiness의 profile 목록에 이 기능의 다섯 profile과 임베딩 profile이 모두 있는지. AI가 이 기능을 끈 채면(503) 재시도에 시간을 쓰지 않도록
     * 흐름과 색인 채우기를 시작하기 전에 본다. 결과는 readinessCache 동안 다시 쓴다.
     */
    public boolean ready() {
        if(!client.configured() || configuration.quarantined()) return false;
        long ttl=properties.readinessCache().toNanos();var cached=readiness;
        if(ttl>0 && cached!=null && System.nanoTime()-cached.expiresAt()<0) return cached.ok();
        boolean ok;
        try { var required=new HashSet<>(properties.profiles());required.add(embeddingProfile());client.ready(required);ok=true; }
        catch(RuntimeException unavailable) { ok=false; }
        readiness=new Ready(ok,System.nanoTime()+Math.max(0,ttl));
        return ok;
    }

    /** 색인 상태가 이 본문을 지금 profile로 나눈 것인지(임베딩이 덜 됐어도). */
    public boolean segmented(JsonNode state,String bodySha256) {
        return state!=null && bodySha256.equals(state.path("body_sha256").asString()) && properties.segmentProfile().equals(state.path("segment_profile").asString())
                && embeddingProfile().equals(state.path("embedding_profile").asString()) && !"failed".equals(state.path("status").asString());
    }
    public JsonNode state(UUID user,UUID note) { return read(()->paragraphs.index(user,note)); }

    /**
     * 노트를 나눠 문단을 바꿔 쓴다. 글이 같은 예전 문단의 임베딩은 그대로 쓴다. note는 NoteSnapshot 모양이다(snapshotId·graphRevision이 있어도 된다).
     * 나누는 사이 노트가 고쳐져 note의 본문이 지금 본문과 다르면 옛 본문으로 색인을 덮지 않고 false다.
     */
    public boolean segment(AnalogyCaller caller,UUID user,JsonNode note) {
        String body=note.path("body").asString(),hash=AiResponseValidator.hash(body);UUID id=UUID.fromString(note.path("noteId").asString());
        ObjectNode request=mapper.createObjectNode();request.set("context",caller.context());request.put("profileVersion",properties.segmentProfile());request.set("note",snapshot(note));
        JsonNode response=caller.call("segment:"+id+":"+hash,AiOperation.ANALOGY_PARAGRAPHS,request,properties.segmentProfile());
        return transaction.execute(status->{
            Map<String,String> previous=paragraphs.embeddings(user,id,embeddingProfile());
            ArrayNode rows=mapper.createArrayNode();
            for(var p:response.path("paragraphs")) {
                List<String> headings=strings(p.path("headingPath"));String textHash=AiResponseValidator.hash(p.path("embeddingText").asString());
                ObjectNode row=rows.addObject().put("id",UUID.randomUUID().toString()).put("ordinal",p.path("ordinal").asInt());
                row.set("headingPath",p.path("headingPath"));row.put("positionKey",positionKey(headings,p.path("headingOccurrence").asInt(),p.path("part").asInt()));
                for(String key:new String[]{"startOffset","endOffset","startLine","endLine"}) row.put(key,p.path(key).asInt());
                row.put("body",p.path("text").asString()).put("textSha256",textHash);
                if(previous.containsKey(textHash)) row.put("embedding",previous.get(textHash).replace("\n",""));
            }
            return paragraphs.replace(user,id,note.path("noteVersion").asInt(),hash,properties.segmentProfile(),embeddingProfile(),rows);
        });
    }

    /** 임베딩이 없는 문단을 요청 묶음으로 나눈다. 글은 문단의 embeddingText(제목 경로 줄 + text)다. */
    public List<List<Text>> missing(UUID user,UUID note) {
        var texts=new ArrayList<Text>();
        for(var row:read(()->paragraphs.unembedded(user,note))) texts.add(new Text(row.path("id").asString(),AnalogyText.embeddingText(strings(row.path("headingPath")),row.path("text").asString())));
        return batches(texts);
    }
    /** 요청 하나에 32개까지, 글자 수 합이 embeddingChars를 넘지 않게 묶는다. 한 글이 그보다 길면 혼자 묶는다. */
    public List<List<Text>> batches(List<Text> texts) {
        var out=new ArrayList<List<Text>>();var current=new ArrayList<Text>();int size=0;
        for(var text:texts) {
            int length=text.text().codePointCount(0,text.text().length());
            if(!current.isEmpty() && (size+length>properties.embeddingBudget() || current.size()>=EMBEDDING_ITEMS)) { out.add(current);current=new ArrayList<>();size=0; }
            current.add(text);size+=length;
        }
        if(!current.isEmpty()) out.add(current);
        return out;
    }
    /** 묶음 하나를 임베딩한다. 벡터는 L2 정규화한 값이다. */
    public Map<String,float[]> embed(AnalogyCaller caller,List<Text> batch) {
        ObjectNode request=mapper.createObjectNode();request.set("context",caller.context());request.put("profileVersion",embeddingProfile());request.put("expectedDimensions",DIMENSIONS);
        ArrayNode items=request.putArray("items");for(var text:batch) items.addObject().put("itemId",text.id()).put("text",text.text());
        JsonNode response=caller.call("embed:"+AiResponseValidator.hash(items.toString()),AiOperation.EMBEDDINGS,request,embeddingProfile());
        var out=new HashMap<String,float[]>();
        for(var item:response.path("items")) out.put(item.path("itemId").asString(),unit(item.path("vector")));
        return out;
    }
    /** 문단 임베딩을 저장하고 저장한 문단 수를 준다. 모두 차면 색인 상태가 ready가 된다. 그 사이 노트를 다시 나눴으면 vectors보다 적다. */
    public int store(UUID user,UUID note,Map<String,float[]> vectors) {
        ArrayNode rows=mapper.createArrayNode();vectors.forEach((id,vector)->rows.addObject().put("id",id).put("embedding",encode(vector)));
        return transaction.execute(status->paragraphs.embed(user,note,rows));
    }

    /**
     * 한가할 때 채우기. 켜진 계정의 노트 가운데 색인이 없거나 낡은 것을 최근에 고친 것부터 골라 AI 호출 하나(분할 또는 임베딩 묶음 하나)만 한다.
     * 한 사용자가 대기열 앞을 차지하지 않게 사용자를 돌아가며 고른다. 색인할 노트가 없었으면 idleRest 동안 조회하지 않고 쉰다
     * (색인할 노트가 생기는 일은 노트 저장이라 {@link #wake}가 깨운다). 쉬기 전에 memoRetention보다 오래 쓰지 않은 단계 결과 보관 행을 조금 지운다.
     * 플래그가 꺼져 있으면 플래그 조회 하나로 끝난다. 기다리는 분석 작업이 있으면 시작하지 않고, 재전송 앞에서도 확인해 양보한다.
     * 일을 했으면 true다. 실패는 그 노트의 시도 횟수로만 남고 indexAttempts번 연속 실패한 노트는 본문이 바뀔 때까지 다시 고르지 않는다.
     */
    public boolean runIdle() {
        // worker의 스케줄러로 예외가 나가면 매초 같은 스택이 찍힌다. 여기서 잡고 종류만 남긴다.
        try { return idle(); }
        catch(RuntimeException failure) { log.warn("비슷한 개념 추천 색인 채우기가 실패했다: {}",failure.getClass().getName());return false; }
    }
    /** 노트를 저장했다. 쉬고 있던 한가할 때 채우기가 다음 차례에 다시 조회한다. */
    public void wake() { restUntil=System.nanoTime(); }
    private boolean idle() {
        if(System.nanoTime()-restUntil<0 || !client.configured()) return false;
        FeatureFlag flag=read(()->flags.findById(FeatureFlag.ANALOGY).orElse(null));
        if(flag==null || !flag.isEnabled()) return false;
        Collection<UUID> scope=null;
        if(!FeatureFlag.AUDIENCE_ALL.equals(flag.getAudience())) {
            var emails=developers.normalizedEmails();if(emails.isEmpty()) return false;
            scope=read(()->paragraphs.users(emails));if(scope.isEmpty()) return false;
        }
        if(read(runs::waiting)) return false;
        final Collection<UUID> users=scope;
        // 사용자마다 가장 최근에 고친 색인할 노트. 지난번에 색인한 사용자 다음 사용자(id 순으로 돌아가며)부터 켜진 사용자를 고른다.
        var first=new java.util.TreeMap<UUID,UUID>();
        for(JsonNode row:read(()->paragraphs.next(users,properties.segmentProfile(),embeddingProfile(),properties.attempts(),IDLE_CANDIDATES)))
            first.putIfAbsent(UUID.fromString(row.path("userId").asString()),UUID.fromString(row.path("noteId").asString()));
        UUID previous=lastUser,user=null;
        var order=new ArrayList<UUID>();
        if(previous!=null) order.addAll(first.tailMap(previous,false).keySet());
        order.addAll(previous==null?first.keySet():first.headMap(previous,true).keySet());
        for(UUID candidate:order) if(features.analogyEnabled(candidate)) { user=candidate;break; }
        if(user==null) {
            // 할 일이 없다. 쉬기 전에 오래 쓰지 않은 단계 결과 보관을 조금 지운다(켜진 상태에서만 여기에 온다).
            restUntil=System.nanoTime()+Math.max(0,properties.idleRest().toNanos());
            write(()->memos.tidy(Math.max(0,properties.memoRetention().toSeconds()),MEMO_TIDY));
            return false;
        }
        if(!ready()) return false;
        lastUser=user;
        return indexStep(user,first.get(user),null)!=Step.HELD;
    }

    /** 추천 worker가 실행에 앞서 색인할 그 사용자의 노트(대기 실행의 요청 노트 가운데 대기 순서로 첫 노트, docs #85). 기다릴 노트가 없으면 null이다. */
    public UUID ahead(UUID user) { return read(()->paragraphs.ahead(user,properties.segmentProfile(),embeddingProfile(),properties.attempts())); }
    /**
     * 추천 worker가 실행을 선점하기 전에 대기 실행의 요청 노트를 지금 본문으로 한 걸음 색인한다(docs #85). 한가할 때 채우기와 같이 한 번에 AI 호출 하나(분할 또는
     * 임베딩 묶음 하나)이고 실패는 그 노트의 연속 실패 수로만 남는다(단계 기록은 남기지 않는다). 다른 점은 셋이다. 대기 중인 분석 작업에는 양보하지 않는다.
     * 호출은 AI 동시 호출의 뒤에서 도는 자리를 써 한 자리를 일반 분석에 남긴다. 임베딩은 일반 분석이 도는 동안 새로 보내지 않는다(재전송 앞에서도 보고, 그때는 실패로 세지
     * 않고 멈춘다). 일반 분석이나 다른 임베딩 때문에 보내지 못했거나 서버가 내려가 멈췄으면 HELD, 실패했으면 FAILED다(worker는 둘 다 그 자리에서 돌아와 다음 tick에
     * 다시 본다). stopping이 켜지면(서버가 내려감) 재전송하지 않는다. 예외를 던지지 않는다.
     */
    public Step indexAhead(UUID user,UUID note,java.util.function.BooleanSupplier stopping) {
        try { return indexStep(user,note,stopping); }
        catch(RuntimeException failure) { log.warn("비슷한 개념 추천의 실행 앞 색인이 실패했다: {}",failure.getClass().getName());return Step.FAILED; }
    }
    /** 색인 한 걸음의 결과. DONE은 걸음을 마쳤다(나누는 사이 노트가 고쳐져 저장하지 않은 것 포함), HELD는 보내지 못했다, FAILED는 실패를 그 노트의 연속 실패 수에 셌다. */
    public enum Step { DONE, HELD, FAILED }
    /** 노트 하나를 한 걸음 색인한다. stopping이 null이면 한가할 때 채우기, 아니면 추천 worker의 실행 앞 색인({@link #indexAhead})이다. */
    private Step indexStep(UUID user,UUID note,java.util.function.BooleanSupplier stopping) {
        boolean ahead=stopping!=null;
        JsonNode doc=read(()->paragraphs.note(user,note));if(doc==null) return Step.HELD;
        String hash=AiResponseValidator.hash(doc.path("body").asString());int version=doc.path("noteVersion").asInt();
        JsonNode state=read(()->paragraphs.index(user,note));boolean segmented=segmented(state,hash);
        AnalogyCaller caller=new IndexCaller(user,doc,hash,stopping);
        try {
            if(!segmented) { segment(caller,user,doc);return Step.DONE; }
            if(state.path("note_version").asInt()!=version) write(()->paragraphs.version(user,note,version));
            var batches=missing(user,note);
            if(batches.isEmpty()) write(()->paragraphs.settle(user,note));
            else {
                // 추천 실행이 임베딩을 보내는 중이면 겹쳐 보내지 않고 이 차례를 넘긴다(다음 tick에 다시 본다).
                if(!embeddingTurn(0)) return Step.HELD;
                try {
                    // 실행 앞 색인은 일반 분석이 도는 동안 임베딩을 새로 보내지 않는다(흐름의 임베딩과 같은 규칙). 다음 tick에 다시 본다.
                    if(ahead && read(runs::analysisRunning)) return Step.HELD;
                    store(user,note,embed(caller,batches.getFirst()));
                } finally { releaseEmbeddingTurn(); }
            }
        } catch(AnalogyStop yielded) { return ahead?Step.HELD:Step.DONE; /* 양보는 실패로 세지 않는다. */ }
        catch(RuntimeException failure) {
            try {
                if(segmented) write(()->paragraphs.embeddingFailed(user,note));
                else write(()->paragraphs.segmentFailed(user,note,version,hash,properties.segmentProfile(),embeddingProfile()));
            } catch(RuntimeException ignored) { /* 노트가 지워졌으면 기록할 곳이 없다. */ }
            return Step.FAILED;
        }
        return Step.DONE;
    }

    /**
     * 색인 호출. 분석 작업이 없으므로 context의 analysisJobId는 그 노트·본문의 색인에 발급한 UUID이고 단계 기록을 쓰지 않는다.
     * 한가할 때 채우기(stopping이 null)는 기다리는 분석 작업이 있으면 보내기 전과 재전송 앞에서 양보한다. 추천 worker의 실행 앞 색인은 양보하지 않고
     * AI 동시 호출의 뒤에서 도는 자리를 쓰며, 임베딩의 재전송 앞에서 일반 분석이 돌고 있으면 보내지 않고 멈춘다(첫 전송 앞은 indexStep이 보았다).
     */
    private final class IndexCaller implements AnalogyCaller {
        private final UUID user,run;
        private final JsonNode note;
        private final java.util.function.BooleanSupplier stopping;
        IndexCaller(UUID user,JsonNode note,String hash,java.util.function.BooleanSupplier stopping) {
            this.user=user;this.note=note;this.stopping=stopping;
            run=UUID.nameUUIDFromBytes(("analogy-index:"+note.path("noteId").asString()+":"+hash).getBytes(StandardCharsets.UTF_8));
        }
        @Override public ObjectNode context() {
            ObjectNode context=mapper.createObjectNode();context.put("analysisJobId",run.toString());context.put("stageExecutionId",run.toString());context.put("userId",user.toString());
            context.set("noteId",note.path("noteId"));context.set("noteVersion",note.path("noteVersion"));context.set("inputRevision",note.path("inputRevision"));
            context.set("graphRevision",note.path("graphRevision"));context.put("pipelineVersion",PIPELINE_VERSION);return context;
        }
        @Override public JsonNode call(String key,AiOperation operation,ObjectNode request,String profile) {
            ((ObjectNode)request.path("context")).put("stageExecutionId",UUID.nameUUIDFromBytes((run+":"+key).getBytes(StandardCharsets.UTF_8)).toString());
            JsonNode body;
            if(stopping==null) {
                Runnable yieldToAnalysis=()->{ if(read(runs::waiting)) throw new AnalogyStop(AnalogyStop.YIELDED); };
                yieldToAnalysis.run();
                body=client.call(operation,request,Instant.now().plus(CALL_LIMIT),yieldToAnalysis,yieldToAnalysis).body();
            } else {
                Instant deadline=Instant.now().plus(CALL_LIMIT);var sent=new java.util.concurrent.atomic.AtomicBoolean();
                Runnable stop=()->{ if(stopping.getAsBoolean()) throw new AnalogyStop(AnalogyStop.YIELDED); };
                Runnable reserve=()->{
                    stop.run();
                    if(operation==AiOperation.EMBEDDINGS && sent.getAndSet(true) && read(runs::analysisRunning)) throw new AnalogyStop(AnalogyStop.YIELDED);
                };
                body=client.call(operation,request,()->deadline,reserve,stop,true).body();
            }
            if(!configuration.accepts(profile,body.path("meta"))) throw new AiCallException(AiCallException.Reason.PROFILE);
            return body;
        }
    }

    /** NoteSnapshot 필드만 남긴다. */
    public ObjectNode snapshot(JsonNode note) {
        ObjectNode snapshot=mapper.createObjectNode();
        for(String key:new String[]{"noteId","noteVersion","inputRevision","title","body"}) snapshot.set(key,note.path(key));
        snapshot.put("bodySha256",AiResponseValidator.hash(note.path("body").asString()));snapshot.set("topic",note.path("topic"));
        return snapshot;
    }
    /** 문단 위치 키의 최대 길이(note_paragraph·analysis_analogy의 CHECK, AnalogyResultRepository의 저장 확인과 같다). */
    public static final int POSITION_KEY_LIMIT=2000;
    /**
     * 문단 위치 키: 제목 경로(제목마다 NFC, 앞뒤 공백 제거, 이어진 공백 한 칸, 소문자)의 JSON 배열, 같은 경로 안 구역 순번, 조각 번호.
     * 긴 제목이 겹겹이 있거나 JSON 이스케이프로 길어져 2,000자를 넘으면 그 키의 SHA-256으로 줄인다. 같은 문단이면 같은 키이고,
     * 넘지 않는 키는 지금과 같다(줄인 키는 "sha256:"으로 시작해 JSON 배열로 시작하는 키와 겹치지 않는다).
     */
    public static String positionKey(List<String> headingPath,int occurrence,int part) {
        ArrayNode path=JsonNodeFactory.instance.arrayNode();
        for(String heading:headingPath) path.add(Normalizer.normalize(heading,Normalizer.Form.NFC).strip().replaceAll("(?U)\\s+"," ").toLowerCase(Locale.ROOT));
        String key=path+"#"+occurrence+"#"+part;
        return key.length()<=POSITION_KEY_LIMIT?key:"sha256:"+AiResponseValidator.hash(key);
    }
    /** 응답 벡터를 L2 정규화한다. 유한하지 않거나 길이가 0이면 계약 위반이다. */
    public static float[] unit(JsonNode vector) {
        double[] values=new double[vector.size()];double norm=0;
        for(int i=0;i<values.length;i++) { values[i]=vector.get(i).asDouble();AiResponseValidator.require(Double.isFinite(values[i]));norm+=values[i]*values[i]; }
        AiResponseValidator.require(norm>0 && Double.isFinite(norm));
        double scale=1/Math.sqrt(norm);float[] out=new float[values.length];
        for(int i=0;i<values.length;i++) out[i]=(float)(values[i]*scale);
        return out;
    }
    /** float32 little-endian(DB의 embedding 형식)을 base64로. */
    public static String encode(float[] vector) {
        var buffer=ByteBuffer.allocate(vector.length*4).order(ByteOrder.LITTLE_ENDIAN);for(float value:vector) buffer.putFloat(value);
        return Base64.getEncoder().encodeToString(buffer.array());
    }
    public static String encode(List<float[]> vectors) {
        var buffer=ByteBuffer.allocate(vectors.stream().mapToInt(v->v.length*4).sum()).order(ByteOrder.LITTLE_ENDIAN);
        for(float[] vector:vectors) for(float value:vector) buffer.putFloat(value);
        return Base64.getEncoder().encodeToString(buffer.array());
    }
    /** DB에서 읽은 base64(PostgreSQL은 줄을 바꾼다)를 1,024차원 벡터들로. */
    public static List<float[]> decode(String base64) {
        var buffer=ByteBuffer.wrap(Base64.getMimeDecoder().decode(base64)).order(ByteOrder.LITTLE_ENDIAN);var out=new ArrayList<float[]>();
        while(buffer.remaining()>=DIMENSIONS*4) { float[] vector=new float[DIMENSIONS];for(int i=0;i<DIMENSIONS;i++) vector[i]=buffer.getFloat();out.add(vector); }
        return out;
    }
    public static List<String> strings(JsonNode array) { var values=new ArrayList<String>();array.forEach(v->values.add(v.asString()));return values; }
    private <T> T read(Supplier<T> query) { return transaction.execute(status->query.get()); }
    private void write(Runnable change) { transaction.executeWithoutResult(status->change.run()); }
}
