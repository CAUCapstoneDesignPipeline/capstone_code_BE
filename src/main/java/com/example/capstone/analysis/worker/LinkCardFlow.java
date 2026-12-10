package com.example.capstone.analysis.worker;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.client.AiLinkReferences;
import com.example.capstone.analysis.client.AiOperation;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.config.LinkCardProperties;
import com.example.capstone.analysis.domain.LinkCard;
import com.example.capstone.analysis.repository.LinkSentenceRepository;
import com.example.capstone.analysis.repository.NoteParagraphRepository;
import com.example.capstone.analysis.service.AiActivationService;
import com.example.capstone.analysis.service.AnalogyIndexService;
import com.example.capstone.analysis.service.AnalogyStop;
import com.example.capstone.analysis.service.LinkRunService;
import com.example.capstone.analysis.service.LinkRunService.Claimed;
import com.example.capstone.analysis.service.LinkRunService.Finished;
import com.example.capstone.analysis.service.LinkRunService.LeaseLostException;

/**
 * 연결형 카드 실행 하나의 흐름(docs #92, api/rules.md "연결형 카드" 2~8단계). 문장 색인 → 후보 찾기(BE) → 선별(screenLinkPairs 한 번) → 순위 → 카드 만들기(generateLinkCard 하나씩)이고
 * 게시는 LinkRunService.finish가 한다. 외부 AI 호출은 DB 트랜잭션 밖에서 하고, 색인 쓰기는 짧은 트랜잭션으로 따로 커밋한다.
 * <ul>
 *   <li>AI 호출은 AI 동시 호출의 뒤에서 도는 자리를 써 일반 분석에 한 자리를 남긴다. 임베딩은 비슷한 개념과 같은 차례(AnalogyIndexService.embeddingTurn)를 써서
 *       서버에서 한 번에 하나만 보내고, 일반 분석이 도는 동안에는 새로 보내지 않는다.</li>
 *   <li>응답 meta는 AiPipelineConfiguration.accepts로만 본다. 맞지 않으면 그 응답만 버리고 AI 전체를 격리하지 않는다.</li>
 *   <li>카드 만들기는 useful인 쌍을 순위대로 하나씩 부른다. ready가 빈자리만큼 나오거나, 이 실행의 호출이 상한에 닿거나, 사용자의 오늘 한도에 닿으면 멈춘다.
 *       한 실행에서 같은 상대 노트의 카드는 한 장만 쓴다. held·known은 저장하지 않고 수와 이유만 남긴다.</li>
 * </ul>
 */
@Component
public class LinkCardFlow {
    private static final Logger log=LoggerFactory.getLogger(LinkCardFlow.class);
    static final Duration CALL_LIMIT=Duration.ofSeconds(130);
    static final int EMBEDDING_ITEMS=32;
    private final LinkCardProperties properties;
    private final LinkRunService runs;
    private final LinkSentenceRepository sentences;
    private final NoteParagraphRepository notes;
    private final AiHttpClient client;
    private final AiPipelineConfiguration configuration;
    private final AnalogyIndexService index;
    private final AiActivationService activation;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;
    private volatile Ready readiness;
    private record Ready(boolean ok,long expiresAt) { }

    public LinkCardFlow(LinkCardProperties properties,LinkRunService runs,LinkSentenceRepository sentences,NoteParagraphRepository notes,AiHttpClient client,
            AiPipelineConfiguration configuration,AnalogyIndexService index,AiActivationService activation,ObjectMapper mapper,TransactionTemplate transaction) {
        this.properties=properties;this.runs=runs;this.sentences=sentences;this.notes=notes;this.client=client;this.configuration=configuration;this.index=index;
        this.activation=activation;this.mapper=mapper;this.transaction=transaction;
    }

    /** AI readiness에 이 기능의 profile 셋과 임베딩 profile이 모두 있는지. 결과는 readinessCache 동안 다시 쓴다. */
    public boolean ready() {
        if(!client.configured() || configuration.quarantined()) return false;
        long ttl=properties.readinessCache().toNanos();var cached=readiness;
        if(ttl>0 && cached!=null && System.nanoTime()-cached.expiresAt()<0) return cached.ok();
        boolean ok;
        try { var required=new HashSet<>(properties.profiles());required.add(index.embeddingProfile());client.ready(required);ok=true; }
        catch(RuntimeException unavailable) { ok=false; }
        readiness=new Ready(ok,System.nanoTime()+Math.max(0,ttl));
        return ok;
    }

    /** 흐름을 그 자리에서 멈춘다. reason은 실행 기록의 이유 코드다. */
    static final class Stop extends RuntimeException {
        final String reason;
        Stop(String reason) { super("Link card flow stopped: "+reason,null,false,false);this.reason=reason; }
    }

    /** 실행 하나를 돌린다. 표시를 잃었으면 LeaseLostException이다(아무것도 적지 않는다). */
    public Finished run(Claimed run) {
        var state=new State(run);
        try {
            JsonNode doc=read(()->notes.note(run.userId(),run.noteId()));
            if(doc==null) return state.finish("skipped","INPUT_LIMIT");
            state.read.put(run.noteId(),AiResponseValidator.hash(doc.path("body").asString()));
            if(!indexNote(state,doc)) return state.finish("partial",AnalogyStop.SUPERSEDED);
            List<LinkCandidates.Sentence> all=read(()->sentences.sentences(run.userId(),properties.sentencesProfile(),index.embeddingProfile())).stream().map(LinkCardFlow::sentence).toList();
            List<LinkCandidates.Sentence> query=all.stream().filter(s->s.noteId().equals(run.noteId())).toList();
            state.sentences=query.size();
            var limits=new LinkCandidates.Limits(properties.queries(),properties.perSentence(),properties.pairs(),properties.neighborLimit(),properties.minCosine());
            List<LinkCandidates.Pair> pairs=LinkCandidates.find(run.noteId(),query,all,runs.excludedPairs(run.userId()),limits);
            state.candidates=pairs.size();
            if(pairs.isEmpty()) return state.finish("completed",null);
            List<LinkCandidates.Pair> useful=screen(state,doc,pairs);
            state.useful=useful.size();
            makeCards(state,doc,useful);
            return state.finish(state.stopped==null?"completed":state.cards.isEmpty()?"failed":"partial",state.stopped);
        } catch(LeaseLostException lost) { throw lost; }
        catch(Stop stop) { return state.finish(state.cards.isEmpty()?"failed":"partial",stop.reason); }
        catch(AiCallException failure) { return state.finish(state.cards.isEmpty()?"failed":"partial",reason(failure)); }
    }

    /** 실행 하나의 진행. */
    private final class State {
        final Claimed run;
        final Instant started=Instant.now(),deadline;
        final List<LinkCard> cards=new ArrayList<>();
        final Map<String,Integer> heldReasons=new LinkedHashMap<>();
        final Map<UUID,String> read=new HashMap<>();
        int sentences,candidates,useful,held,known,attempts;
        Long inputTokens,outputTokens;
        String stopped;
        State(Claimed run) { this.run=run;deadline=started.plus(properties.runLimit()); }
        void usage(JsonNode usage) {
            if(usage.isMissingNode() || usage.isNull()) return;
            inputTokens=(inputTokens==null?0:inputTokens)+usage.path("inputTokens").asLong();outputTokens=(outputTokens==null?0:outputTokens)+usage.path("outputTokens").asLong();
        }
        Finished finish(String status,String reason) {
            return new Finished(status,"completed".equals(status)?null:reason,sentences,candidates,useful,cards,held,known,heldReasons,inputTokens,outputTokens,read);
        }
    }

    /**
     * 지금 노트의 문장 색인을 지금 본문에 맞춘다. 본문 해시와 두 profile이 같으면 문장을 다시 뽑지 않고, 임베딩이 없는 문장만 임베딩한다.
     * 뽑는 사이 노트가 고쳐져 옛 본문으로 덮지 않았으면 false다. 실패는 그 노트의 연속 실패 수로 남기고 예외를 그대로 던진다.
     */
    private boolean indexNote(State state,JsonNode doc) {
        Claimed run=state.run;String hash=AiResponseValidator.hash(doc.path("body").asString());int version=doc.path("noteVersion").asInt();
        JsonNode current=read(()->sentences.index(run.userId(),run.noteId()));
        boolean extracted=current!=null && hash.equals(current.path("body_sha256").asString()) && properties.sentencesProfile().equals(current.path("sentence_profile").asString())
                && index.embeddingProfile().equals(current.path("embedding_profile").asString()) && !"failed".equals(current.path("status").asString());
        // 같은 본문·profile로 indexAttempts번 연속 실패한 노트는 본문이 바뀔 때까지 다시 부르지 않는다(실행은 INDEX_FAILED로 끝난다).
        if(current!=null && "failed".equals(current.path("status").asString()) && hash.equals(current.path("body_sha256").asString())
                && properties.sentencesProfile().equals(current.path("sentence_profile").asString()) && current.path("attempts").asInt()>=properties.indexRetries())
            throw new Stop("INDEX_FAILED");
        try {
            if(!extracted) {
                ObjectNode request=request(state,doc,properties.sentencesProfile());request.set("note",snapshot(doc));
                JsonNode response=call(state,"sentences:"+hash,AiOperation.LINK_SENTENCES,request,properties.sentencesProfile());
                Map<String,String> previous=read(()->sentences.embeddings(run.userId(),run.noteId(),index.embeddingProfile()));
                ArrayNode rows=mapper.createArrayNode();var ids=new HashSet<UUID>();int ordinal=0;
                for(var sentence:response.path("sentences")) {
                    String text=sentence.path("text").asString(),keyword=sentence.path("keyword").asString();UUID id=AiLinkReferences.sentenceId(run.noteId(),keyword,text);
                    if(!ids.add(id)) continue;     // 같은 키워드·같은 text는 한 문장이다
                    String textHash=AiResponseValidator.hash(text);
                    ObjectNode row=rows.addObject().put("id",id.toString()).put("ordinal",ordinal++).put("keyword",keyword).put("text",text)
                            .put("startOffset",sentence.path("startOffset").asInt()).put("endOffset",sentence.path("endOffset").asInt()).put("quote",sentence.path("quote").asString())
                            .put("textSha256",textHash);
                    row.set("aliases",sentence.path("aliases"));row.set("terms",mapper.valueToTree(AiLinkReferences.terms(text)));
                    if(previous.containsKey(textHash)) row.put("embedding",previous.get(textHash));
                }
                boolean stored=Boolean.TRUE.equals(transaction.execute(status->sentences.replace(run.userId(),run.noteId(),version,hash,properties.sentencesProfile(),index.embeddingProfile(),rows)));
                if(!stored) return false;
            }
            List<JsonNode> missing=read(()->sentences.unembedded(run.userId(),run.noteId()));
            for(int from=0;from<missing.size();from+=EMBEDDING_ITEMS) {
                List<JsonNode> batch=missing.subList(from,Math.min(missing.size(),from+EMBEDDING_ITEMS));
                Map<String,float[]> vectors=embed(state,batch);
                ArrayNode rows=mapper.createArrayNode();vectors.forEach((id,vector)->rows.addObject().put("id",id).put("embedding",AnalogyIndexService.encode(vector)));
                transaction.executeWithoutResult(status->sentences.embed(run.userId(),run.noteId(),rows));
            }
            return true;
        } catch(LeaseLostException | Stop stop) { throw stop; }
        catch(RuntimeException failure) {
            try { transaction.executeWithoutResult(status->sentences.failed(run.userId(),run.noteId(),version,hash,properties.sentencesProfile(),index.embeddingProfile())); }
            catch(RuntimeException ignored) { /* 노트가 지워졌으면 기록할 곳이 없다. */ }
            throw failure;
        }
    }

    /** 문장 묶음 하나를 임베딩한다. 차례를 얻을 때까지, 일반 분석이 도는 동안은 기다린다(실행 시간 안에서). 벡터는 L2 정규화한 값이다. */
    private Map<String,float[]> embed(State state,List<JsonNode> batch) {
        while(true) {
            alive(state);
            if(runs.analysisRunning()) { pause(500);continue; }
            if(!index.embeddingTurn(500)) continue;
            try {
                // 차례를 기다리는 사이 일반 분석이 시작됐으면 보내지 않고 다시 기다린다.
                if(runs.analysisRunning()) continue;
                ObjectNode request=request(state,null,index.embeddingProfile());request.put("expectedDimensions",AnalogyIndexService.DIMENSIONS);
                ArrayNode items=request.putArray("items");for(var row:batch) items.addObject().put("itemId",row.path("id").asString()).put("text",row.path("text").asString());
                JsonNode response=call(state,"embed:"+AiResponseValidator.hash(items.toString()),AiOperation.EMBEDDINGS,request,index.embeddingProfile());
                var out=new HashMap<String,float[]>();
                for(var item:response.path("items")) out.put(item.path("itemId").asString(),AnalogyIndexService.unit(item.path("vector")));
                return out;
            } finally { index.releaseEmbeddingTurn(); }
        }
    }

    /** 후보를 한 요청으로 선별하고 useful인 쌍을 순위대로 준다. */
    private List<LinkCandidates.Pair> screen(State state,JsonNode doc,List<LinkCandidates.Pair> pairs) {
        ObjectNode request=request(state,doc,properties.screenProfile());ArrayNode items=request.putArray("pairs");
        var byId=new HashMap<String,LinkCandidates.Pair>();
        for(var pair:pairs) {
            String id=UUID.nameUUIDFromBytes(("link-screen-pair:"+pair.fingerprint()).getBytes(StandardCharsets.UTF_8)).toString();byId.put(id,pair);
            ObjectNode item=items.addObject().put("pairId",id);
            item.putObject("a").put("keyword",pair.a().keyword()).put("text",pair.a().text());item.putObject("b").put("keyword",pair.b().keyword()).put("text",pair.b().text());
        }
        JsonNode response=call(state,"screen:"+AiResponseValidator.hash(items.toString()),AiOperation.LINK_SCREENINGS,request,properties.screenProfile());
        state.usage(response.path("usage"));
        var useful=new ArrayList<LinkCandidates.Pair>();
        for(var result:response.path("results")) if("useful".equals(result.path("label").asString())) useful.add(byId.get(result.path("pairId").asString()));
        useful.sort(LinkCandidates.ORDER);
        return useful;
    }

    /** useful인 쌍을 순위대로 카드로 만든다. 멈춘 이유가 있으면 state.stopped에 남긴다. */
    private void makeCards(State state,JsonNode doc,List<LinkCandidates.Pair> ranked) {
        Claimed run=state.run;var counterparts=new HashSet<UUID>();
        String body=doc.path("body").asString();
        for(var pair:ranked) {
            if(state.cards.size()>=run.slots()) return;
            if(state.attempts>=properties.attempts()) return;
            if(run.used()+state.attempts>=properties.daily()) return;
            if(counterparts.contains(pair.b().noteId())) continue;
            // 상대 노트의 지금 본문. 색인이 지금 본문과 맞을 때만 후보가 됐으므로 근거 문장이 그대로 있어야 한다.
            JsonNode other=read(()->notes.note(run.userId(),pair.b().noteId()));
            if(other==null || !quoted(body,pair.a()) || !quoted(other.path("body").asString(),pair.b())) continue;
            ObjectNode request=request(state,doc,properties.cardProfile());
            side(request.putObject("a"),pair.a(),doc.path("title").asString());side(request.putObject("b"),pair.b(),other.path("title").asString());
            runs.countAttempt(run);state.attempts++;
            JsonNode response;
            try { response=call(state,"card:"+pair.fingerprint(),AiOperation.LINK_CARDS,request,properties.cardProfile()); }
            catch(AiCallException failure) {
                // 응답이 계약에 맞지 않거나 표식이 다르면 그 응답만 버린다. 웹 검색이 꺼졌거나 AI가 응답하지 못하면 이 실행을 멈춘다.
                // AI가 재시도 가능으로 표시한 500 INTERNAL·502 MODEL_PROVIDER_ERROR는 AiHttpClient가 UNAVAILABLE로 주므로 건너뛰지 않고 AI_UNAVAILABLE로 멈춘다.
                if(failure.reason()==AiCallException.Reason.INVALID_RESPONSE || failure.reason()==AiCallException.Reason.PROFILE) continue;
                state.stopped=reason(failure);return;
            }
            state.usage(response.path("usage"));
            switch(response.path("status").asString()) {
                case "ready" -> {
                    JsonNode source=response.path("sources").get(0);
                    var warnings=new ArrayList<String>();response.path("warnings").forEach(w->warnings.add(w.asString()));
                    state.cards.add(new LinkCard(side(pair.a(),doc),side(pair.b(),other),response.path("conclusion").asString(),
                            new LinkCard.Source(source.path("summary").asString(),source.path("sourceUrl").asString()),
                            response.path("reach").isNull()?null:response.path("reach").asString(),warnings,response.path("fingerprint").asString()));
                    state.read.put(pair.b().noteId(),AiResponseValidator.hash(other.path("body").asString()));
                    counterparts.add(pair.b().noteId());
                }
                case "held" -> { state.held++;response.path("reasons").forEach(r->state.heldReasons.merge(r.asString(),1,Integer::sum)); }
                default -> state.known++;
            }
        }
    }
    private static boolean quoted(String body,LinkCandidates.Sentence s) {
        return s.startOffset()>=0 && s.endOffset()<=body.length() && s.startOffset()<s.endOffset() && body.substring(s.startOffset(),s.endOffset()).equals(s.quote());
    }
    private static LinkCard.Side side(LinkCandidates.Sentence s,JsonNode doc) {
        return new LinkCard.Side(s.noteId(),doc.path("noteVersion").asInt(),s.startOffset(),s.endOffset(),s.quote());
    }
    private static void side(ObjectNode node,LinkCandidates.Sentence s,String title) {
        node.put("sentenceId",s.id().toString()).put("noteId",s.noteId().toString()).put("noteTitle",title).put("keyword",s.keyword()).put("text",s.text());
    }

    /** 요청의 뼈대(context와 profileVersion). context의 noteId·버전은 지금 노트의 것이다. stageExecutionId는 call이 다시 채운다. */
    private ObjectNode request(State state,JsonNode doc,String profile) {
        Claimed run=state.run;ObjectNode request=mapper.createObjectNode();ObjectNode context=request.putObject("context");
        context.put("analysisJobId",run.jobId().toString()).put("stageExecutionId",run.jobId().toString()).put("userId",run.userId().toString()).put("noteId",run.noteId().toString());
        JsonNode note=doc!=null?doc:read(()->notes.note(run.userId(),run.noteId()));
        if(note==null) throw new Stop(AnalogyStop.SUPERSEDED);
        context.set("noteVersion",note.path("noteVersion"));context.set("inputRevision",note.path("inputRevision"));context.put("graphRevision",run.graphRevision());
        context.put("pipelineVersion",AnalogyIndexService.PIPELINE_VERSION);
        request.put("profileVersion",profile);
        return request;
    }
    /** NoteSnapshot 필드만 남긴다. */
    private ObjectNode snapshot(JsonNode note) {
        ObjectNode snapshot=mapper.createObjectNode();
        for(String key:new String[]{"noteId","noteVersion","inputRevision","title","body"}) snapshot.set(key,note.path(key));
        snapshot.put("bodySha256",AiResponseValidator.hash(note.path("body").asString()));snapshot.set("topic",note.path("topic"));
        return snapshot;
    }

    /**
     * AI 호출 한 번. 보내기 전과 재전송 앞마다 실행의 표시와 실행 시간을 보고, AI 사용이 꺼졌으면 보내지 않는다. 응답은 스키마·참조 검사를 지났고
     * meta가 accepts를 통과한 것이다(맞지 않으면 PROFILE 예외, 격리는 하지 않는다).
     */
    private JsonNode call(State state,String key,AiOperation operation,ObjectNode request,String profile) {
        alive(state);
        ((ObjectNode)request.path("context")).put("stageExecutionId",UUID.nameUUIDFromBytes((state.run.jobId()+":link:"+key).getBytes(StandardCharsets.UTF_8)).toString());
        Instant limit=Instant.now().plus(CALL_LIMIT),deadline=limit.isBefore(state.deadline)?limit:state.deadline;
        Runnable check=()->{ alive(state);if(!activation.configured()) throw new AiCallException(AiCallException.Reason.UNAVAILABLE); };
        JsonNode body=client.call(operation,request,()->deadline,check,()->alive(state),true).body();
        if(!configuration.accepts(profile,body.path("meta"))) {
            log.warn("연결형 카드 응답의 표식이 맞지 않아 버린다: {} job={}",operation,state.run.jobId());
            throw new AiCallException(AiCallException.Reason.PROFILE);
        }
        return body;
    }
    /** 표시를 잃었으면 LeaseLostException, 실행 시간이 다 됐으면 TIMEOUT으로 멈춘다. */
    private void alive(State state) {
        if(state.run.lost()) throw new LeaseLostException();
        if(!Instant.now().isBefore(state.deadline)) throw new Stop("TIMEOUT");
    }
    private static void pause(long millis) {
        try { Thread.sleep(millis); } catch(InterruptedException interrupted) { Thread.currentThread().interrupt();throw new Stop("AI_UNAVAILABLE"); }
    }
    static String reason(AiCallException failure) {
        return switch(failure.reason()) {
            case UNAVAILABLE,CONFIGURATION -> "AI_UNAVAILABLE";
            case TIMEOUT -> "TIMEOUT";
            default -> failure.reason().name();
        };
    }
    private static LinkCandidates.Sentence sentence(JsonNode row) {
        var aliases=new ArrayList<String>();row.path("aliases").forEach(a->aliases.add(a.asString()));
        var terms=new ArrayList<String>();row.path("terms").forEach(t->terms.add(t.asString()));
        List<float[]> vectors=AnalogyIndexService.decode(row.path("embedding").asString());
        return new LinkCandidates.Sentence(UUID.fromString(row.path("id").asString()),UUID.fromString(row.path("noteId").asString()),row.path("noteVersion").asInt(),
                row.path("noteTitle").asString(),row.path("ordinal").asInt(),row.path("keyword").asString(),aliases,row.path("text").asString(),
                row.path("startOffset").asInt(),row.path("endOffset").asInt(),row.path("quote").asString(),terms,vectors.isEmpty()?null:vectors.getFirst());
    }
    private <T> T read(Supplier<T> query) { return transaction.execute(status->query.get()); }
}
