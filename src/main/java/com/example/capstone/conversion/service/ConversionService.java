package com.example.capstone.conversion.service;

import java.io.InputStream;
import java.time.*;
import java.text.Normalizer;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.*;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.config.HandwritingProperties;
import com.example.capstone.conversion.client.ConversionAiClient;
import com.example.capstone.conversion.repository.ConversionRepository;
import com.example.capstone.conversion.worker.DocumentConverter;
import com.example.capstone.user.repository.AppUserRepository;
import com.example.capstone.note.service.NoteService;
import com.example.capstone.note.dto.request.NoteCreateRequest;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.global.feature.service.FeatureFlagService;
import static com.example.capstone.conversion.service.ConversionErrors.*;

@Service
public class ConversionService {
    private final ConversionRepository db;private final AppUserRepository users;private final NoteService notes;private final SourceStorage storage;private final ConversionWire wire;private final ObjectMapper mapper;private final ConversionProperties config;private final ObjectProvider<DocumentConverter> converters;private final TransactionTemplate tx;private final FeatureFlagService features;private final ConversionAiClient ai;private final HandwritingProperties handwriting;private final ObjectProvider<ConversionUsageService> usage;
    public ConversionService(ConversionRepository db,AppUserRepository users,NoteService notes,SourceStorage storage,ConversionWire wire,ObjectMapper mapper,ConversionProperties config,ObjectProvider<DocumentConverter> converters,PlatformTransactionManager transactions,FeatureFlagService features,
            ConversionAiClient ai,HandwritingProperties handwriting,ObjectProvider<ConversionUsageService> usage) { this.db=db;this.users=users;this.notes=notes;this.storage=storage;this.wire=wire;this.mapper=mapper;this.config=config;this.converters=converters;tx=new TransactionTemplate(transactions);this.features=features;this.ai=ai;this.handwriting=handwriting;this.usage=usage; }
    public boolean configured() { try { var engine=converters.getIfAvailable();return config.enabled() && config.bounded() && storage.configured() && config.budgetMicrounits()>0 && config.currency()!=null && config.currency().matches("[A-Z]{3}") && engine!=null && engine.configured() && engine.engineRevision()!=null && !engine.engineRevision().isBlank() && engine.engineRevision().length()<=200; }catch(RuntimeException invalid){return false;} }
    /**
     * 필기 변환 요청을 받을 수 있는 서버인가(rules.md "켜기 전에 갖출 것"의 1~3): 파일 변환이 갖춰졌고, AI 서버 호출 설정(주소·서비스 토큰)과
     * 외부 모델 회사의 식별자, 양수인 쪽당 추정 비용과 한 달 예산이 있으며, 분석 AI의 운영 차단(release 승인·중지 파일)에 걸려 있지 않다.
     * 앞의 설정이 갖춰지지 않은 서버(운영의 지금 상태)는 차단 검사까지 가지 않아 DB나 네트워크를 쓰지 않는다.
     */
    public boolean handwritingReady() { return handwritingConfigured() && ai.permitted(); }
    /** 필기 변환의 설정(위의 운영 차단을 뺀 것)이 갖춰졌는가. 진행 중인 작업을 이어 하고 끝내는 길은 이것만 본다(차단 중에는 남은 쪽이 UNAVAILABLE로 끝난다). */
    public boolean handwritingConfigured() { return config.handwritingBudgeted() && ai.configured() && configured(); }
    public JsonNode upload(UUID user,InputStream input,String media) {
        var file=storage.put(input,media);UUID id=UUID.randomUUID();
        try { return tx.execute(status->{lock(user);db.upload(id,user,file);return wire.receipt(db.file(user,id,false));}); }
        catch(RuntimeException failure) { storage.discard(file);throw failure; }
    }
    private void lock(UUID user) { users.lockById(user).orElseThrow(ConversionErrors::missing); }
    private UUID id(JsonNode node,String key) { return UUID.fromString(node.path(key).asString()); }
    private JsonNode source(UUID user,UUID file,boolean locked) {
        JsonNode f=db.file(user,file,locked);if(f==null || !f.path("deleted_at").isNull() || (!Instant.parse(f.path("expires_at").asString()).isAfter(Instant.now()) && !db.retained(user,file)))throw missing();return f;
    }
    private JsonNode ownedJob(UUID user,UUID job,boolean locked) { JsonNode j=db.job(user,job,locked);if(j==null)throw missing();return j; }
    /** 원본 내려받기. 내용은 확인을 마친 스트림으로 넘겨 30MiB 파일을 힙에 올리지 않는다. 받는 쪽이 닫는다. */
    public record Download(java.io.InputStream content,long size,String media,String hash) { }
    @Transactional(readOnly=true) public Download download(UUID user,UUID file) { var f=source(user,file,false);long size=f.path("byte_size").asLong();return new Download(storage.open(id(f,"object_key"),f.path("content_sha256").asString(),size),size,f.path("media_type").asString(),f.path("content_sha256").asString()); }
    @Transactional public void deleteSource(UUID user,UUID file) { lock(user);var row=db.file(user,file,true);if(row==null)throw missing();db.tombstone(user,file); }
    @Transactional public void expireSourceIfEligible(UUID user,UUID file) {
        lock(user);var row=db.file(user,file,true);
        if(row==null)return;
        db.purgeDeletedConfirmationContent(user,file);
        if(!db.retained(user,file) && (!Instant.parse(row.path("expires_at").asString()).isAfter(Instant.now()) || db.deletedConfirmedNote(user,file)))db.tombstone(user,file);
    }
    @Transactional public JsonNode start(UUID user,JsonNode request) {
        wire.fields(request,List.of("fileId","idempotencyKey"),List.of("handwritten"));UUID file=wire.uuid(request.path("fileId"));String key=wire.text(request.path("idempotencyKey"),1,80);boolean handwritten=wire.handwritten(request);
        // 판정 순서(rules.md "필기 변환"): 1) 형식. 필기 변환이 꺼진 계정의 handwritten=true는 글자 층으로 바꿔 받지 않고 400이다.
        if(handwritten && !features.convertHandwritingEnabled(user))throw handwritingOff();
        // 2) 파일 3) 변환이 갖춰지지 않음
        lock(user);source(user,file,true);if(!configured())throw unavailable();
        // 3) handwritten=true인데 서버에 필기의 길이 갖춰지지 않음(AI 서버 호출 설정, 회사 식별자, 쪽당 비용, 한 달 예산)
        if(handwritten && !handwritingReady())throw unavailable();
        // 4) 이 계정의 마감 지난 작업을 끝내고 잡아 둔 쪽을 돌려준다
        db.expireJobs(user);
        // 5) 같은 멱등 키: fileId나 handwritten이 다르면 409. 같으면 앞 작업이고 다시 잡아 두지 않으며 한도와 예산을 따지지 않는다
        var replay=db.replay(user,key);
        if(replay!=null) { var prior=ownedJob(user,id(replay,"job_id"),false);if(!id(replay,"file_id").equals(file) || prior.path("handwritten").asBoolean(false)!=handwritten)throw conflict();return view(user,prior); }
        // 6) 같은 파일의 진행 중인 작업: handwritten이 다르면 409. 같으면 그 작업에 붙는다(다시 잡아 두지 않는다)
        var active=db.active(user,file);UUID job;
        if(active!=null) { if(active.path("handwritten").asBoolean(false)!=handwritten)throw conflict();job=id(active,"id"); }
        else if(handwritten) {
            // 7) 서버 전체의 이번 달 예산을 다 씀 → 503. 8) 쪽 수 한도를 넘게 됨 → 409(바깥 트랜잭션을 되돌린다).
            // 잡아 두기(사용량 줄 잠금) 뒤에는 새 작업 행을 넣기만 하고 다른 작업 행을 잠그지 않는다. 일괄 정산은 작업 행 → 사용량 줄 순서로 잠근다.
            var counter=usage.getObject();if(counter.budgetExhausted())throw unavailable();
            int pages=pageCount(user,file);LocalDate period=counter.reserve(user,pages);
            job=UUID.randomUUID();db.createHandwriting(user,file,job,key,HandwritingProperties.ENGINE_REVISION,UUID.randomUUID(),period,pages,handwriting.queueSeconds());
        }
        else { job=UUID.randomUUID();db.create(user,file,job,key,converters.getObject().engineRevision()); }
        db.submit(user,file,job,key);return view(user,ownedJob(user,job,false));
    }
    private int pageCount(UUID user,UUID file) { var f=db.file(user,file,false);if(f==null)throw missing();return f.path("page_count").asInt(); }
    /**
     * 작업의 공개 모양. 글자 층 작업은 지금 그대로다(새 필드 없음, 추가 조회 없음). 필기 작업에만 handwritten과 progress(전체 쪽 수, 이번 시도에서 처리가 끝난 쪽 수)를 붙인다.
     * trace_id·토큰·쪽마다의 engineRevision 같은 내부 값은 싣지 않는다.
     */
    private JsonNode view(UUID user,JsonNode row) {
        var out=wire.job(row);if(!row.path("handwritten").asBoolean(false))return out;
        var f=db.file(user,id(row,"file_id"),false);
        out.put("handwritten",true);out.putObject("progress").put("totalPages",f==null?Math.max(1,row.path("reserved_pages").asInt(1)):f.path("page_count").asInt()).put("finishedPages",row.path("finished_pages").asInt());
        return out;
    }
    @Transactional public JsonNode get(UUID user,UUID job) { lock(user);db.expireJobs(user);return view(user,ownedJob(user,job,false)); }
    @Transactional(readOnly=true) public JsonNode result(UUID user,UUID job) { var j=ownedJob(user,job,false);source(user,id(j,"file_id"),false);if(!j.path("status").asString().equals("succeeded") || j.path("result").isNull())throw conflict();return j.path("result"); }
    @Transactional public void cancel(UUID user,UUID job) { lock(user);var existing=ownedJob(user,job,false);source(user,id(existing,"file_id"),true);ownedJob(user,job,true);if(db.confirmation(user,job)!=null)throw conflict();db.cancel(user,job); }
    @Transactional public JsonNode confirm(UUID user,UUID job,JsonNode request) {
        wire.fields(request,"expectedResultRevision","idempotencyKey","title","topicId","markdown","expectedMarkdownSha256");int revision=wire.integer(request.path("expectedResultRevision"),1,Integer.MAX_VALUE);String key=wire.text(request.path("idempotencyKey"),1,80);
        String title=TextValidation.title(wire.text(request.path("title"),0,Integer.MAX_VALUE),"title","제목",200);UUID topic=request.path("topicId").isNull()?null:wire.uuid(request.path("topicId"));
        String markdown=Normalizer.normalize(wire.text(request.path("markdown"),0,Integer.MAX_VALUE),Normalizer.Form.NFC);if(markdown.codePointCount(0,markdown.length())>50000)throw invalid();String hash=wire.hash(request.path("expectedMarkdownSha256"));if(!AiResponseValidator.hash(markdown).equals(hash))throw invalid();
        var normalized=mapper.createObjectNode().put("expectedResultRevision",revision).put("idempotencyKey",key).put("title",title).put("markdown",markdown).put("expectedMarkdownSha256",hash);if(topic==null)normalized.putNull("topicId");else normalized.put("topicId",topic.toString());String payloadHash=AiResponseValidator.hash(AiResponseValidator.canonicalJson(normalized));
        lock(user);var existing=ownedJob(user,job,false);UUID file=id(existing,"file_id");var f=source(user,file,true);var j=ownedJob(user,job,true);var prior=db.confirmation(user,job);
        if(prior!=null) { if(prior.path("note_id").isNull())throw missing();if(!prior.path("idempotency_key").asString().equals(key) || !prior.path("request_sha256").asString().equals(payloadHash))throw conflict();return confirmationView(user,prior); }
        if(db.confirmationKeyTaken(user,key) || !j.path("status").asString().equals("succeeded") || j.path("result_revision").asInt()!=revision)throw conflict();
        var create=mapper.createObjectNode().put("title",title).put("body",markdown);if(topic==null)create.putNull("topicId");else create.put("topicId",topic.toString());var note=notes.create(user,mapper.treeToValue(create,NoteCreateRequest.class));
        // 필기 변환의 대응은 서버가 원본과 같다고 확인하지 못하므로 본문을 고쳤든 아니든 unverified다.
        String mapping=!j.path("handwritten").asBoolean(false) && hash.equals(j.path("result").path("markdownSha256").asString())?"verified":"unverified";var mappings=j.path("result").path("mappings").deepCopy();
        if(!mapping.equals("verified"))for(var item:mappings)((tools.jackson.databind.node.ObjectNode)item).put("status","unverified");
        else if(mappings.size()==0 || java.util.stream.StreamSupport.stream(mappings.spliterator(),false).anyMatch(n->!n.path("status").asString().equals("verified")))mapping="unverified";
        db.confirm(user,job,file,key,payloadHash,note.id(),note.version(),revision,mapping,f.path("content_sha256").asString(),hash,mappings);return confirmationView(user,db.confirmation(user,job));
    }
    private JsonNode confirmationView(UUID user,JsonNode snapshot) {
        var note=notes.get(user,id(snapshot,"note_id"));var response=(tools.jackson.databind.node.ObjectNode)wire.confirmed(snapshot);
        // 이력의 본문/영역은 보존하되 현재 노트에 대한 verified 의미로 재사용하지 않는다.
        if(note.version()!=snapshot.path("note_version").asInt() || !AiResponseValidator.hash(note.body()).equals(snapshot.path("markdown_sha256").asString()))response.put("mappingStatus","unverified");
        return response;
    }
    @Transactional public JsonNode claim(UUID lease) { if(!configured())return null;return db.claim(lease); }
    @Transactional public JsonNode attempt(UUID user,UUID job,UUID lease,UUID attempt) {
        lock(user);var initial=ownedJob(user,job,false);var f=source(user,id(initial,"file_id"),true);var j=ownedJob(user,job,true);if(!configured() || !db.valid(j,lease) || !j.path("engine_revision").asString().equals(converters.getObject().engineRevision()) || !db.reserve(job,lease,attempt))throw new Lost();
        var request=mapper.createObjectNode().put("contractRevision",ConversionWire.REVISION).put("jobId",job.toString()).put("attemptId",attempt.toString()).put("ownerId",user.toString()).put("conversionRevision",j.path("conversion_revision").asInt()).put("idempotencyKey",j.path("idempotency_key").asString());
        request.putObject("source").put("fileId",f.path("id").asString()).put("contentSha256",f.path("content_sha256").asString()).put("mediaType",f.path("media_type").asString()).put("byteSize",f.path("byte_size").asLong()).put("pageCount",f.path("page_count").asInt()).put("objectRef",f.path("object_key").asString());
        request.putObject("limits").put("maxBytes",PrivateSourceStorage.MAX_BYTES).put("maxPages",PrivateSourceStorage.MAX_PAGES).put("maxPixelsPerPage",25_000_000).put("timeoutSeconds",config.callSeconds()).put("maxCostMicrounits",config.budgetMicrounits()).put("currency",config.currency());return request;
    }
    @Transactional public boolean heartbeat(UUID job,UUID lease) { return configured() && db.heartbeat(job,lease); }
    @Transactional public void finish(UUID user,UUID job,UUID lease,JsonNode request,JsonNode response,String error) {
        lock(user);var initial=ownedJob(user,job,false);JsonNode f=db.file(user,id(initial,"file_id"),true);var j=ownedJob(user,job,true);
        if(!db.valid(j,lease))return;
        if(!configured() || !j.path("engine_revision").asString().equals(converters.getObject().engineRevision()) || f==null || !f.path("deleted_at").isNull() || (!Instant.parse(f.path("expires_at").asString()).isAfter(Instant.now()) && !db.retained(user,id(f,"id")))) { db.cancel(user,job);return; }
        if(response!=null && (request==null || !j.path("attempt_id").asString().equals(request.path("attemptId").asString()) || j.path("conversion_revision").asInt()!=request.path("conversionRevision").asInt()))throw new Lost();
        db.finish(job,lease,response,error,countedPages(response));
    }
    /** 옮기는 데 성공한 필기 쪽 수(route가 handwriting이고 status가 converted인 쪽). 글자 층 변환의 결과나 결과가 없는 끝남은 0이다. */
    static int countedPages(JsonNode response) {
        if(response==null)return 0;int n=0;for(var page:response.path("pages"))if(page.path("route").asString("").equals("handwriting") && page.path("status").asString("").equals("converted"))n++;return n;
    }
    public static final class Lost extends RuntimeException { public Lost(){super("Conversion lease changed");} }
}
