package com.example.capstone.candidate.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.repository.AnalogyRecommendationRepository;
import com.example.capstone.analysis.repository.AnalogyRunRepository;
import com.example.capstone.analysis.repository.AnalysisReviewRepository;
import com.example.capstone.analysis.repository.AnalysisWorkRepository;
import com.example.capstone.analysis.repository.LinkRecommendationRepository;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.analysis.service.AnalysisService;
import com.example.capstone.candidate.config.RecommendationProperties;
import com.example.capstone.candidate.dto.request.RecommendationFeedbackRequest;
import com.example.capstone.candidate.dto.request.ReviewEventRequest;
import com.example.capstone.candidate.dto.response.RecommendationJobResponse;
import com.example.capstone.candidate.dto.response.RecommendationListResponse;
import com.example.capstone.concept.service.TopicHierarchy;
import com.example.capstone.topic.service.TopicService;
import com.example.capstone.candidate.dto.response.RecommendationResponse;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 추천 작업은 노트 분석 작업을 공개용 모양으로 투영한 것이다.
 * 대체된 작업은 같은 노트의 최신 작업을 따르고, 끝난 작업은 노트가 지워질 때까지 보관한다.
 * 추천 하나는 주장(지문 여럿을 묶음)이고, 보일지와 답할 수 있는지는 작업이 아니라 근거 문장이 지금 본문에 있는지로 정한다({@link RecommendationRepository#open}).
 * 비슷한 개념 추천(kind=analogy, {@link AnalogyRecommendationRepository})은 이 사용자에게 기능이 켜져 있을 때만 두 종류를 합쳐 준다.
 * 꺼져 있으면 기존 추천 조회만 쓰므로 응답 본문이 그 카드가 없을 때와 글자 그대로 같고(kind·analogy 필드도 없다), 그 카드의 id는 없는 추천과 같게 404다.
 * 연결형 카드(kind=link, {@link LinkRecommendationRepository})도 같은 방식이다. 기능 플래그 link_cards가 켜진 사용자에게만 합치고,
 * kind 필드는 두 기능 가운데 하나라도 켜진 사용자에게 모든 카드에 준다.
 * MCP 도구는 켜져 있어도 새 결론 카드만 준다({@link #getConclusions}).
 * "찾은 연결"(connections_home)이 켜진 계정만 카드 장수를 설정값({@link RecommendationProperties})으로 줄이고 검사 결과 순으로 줄 세운다.
 * 꺼진 계정과 MCP 도구는 지금처럼 가장 새 것부터 {@value #LIMIT}장이다.
 */
@Service
@EnableConfigurationProperties(RecommendationProperties.class)
public class RecommendationService {
    /** 한 작업이 돌려주는 추천 수 상한. */
    public static final int LIMIT=RecommendationRepository.CARD_LIMIT;
    /** 한 작업이 돌려주는 비슷한 개념 추천 수 상한(새 결론 추천 뒤에 붙는다). */
    public static final int ANALOGY_LIMIT=AnalogyRecommendationRepository.CARD_LIMIT;
    /** 한 작업이 돌려주는 연결형 카드 수 상한(비슷한 개념 추천 뒤에 붙는다). */
    public static final int LINK_LIMIT=LinkRecommendationRepository.CARD_LIMIT;
    public static final String RECOMMENDED="RECOMMENDED",NONE="NO_RECOMMENDATIONS",FAILED="RECOMMENDATION_FAILED";
    public static final String CONCLUSION="conclusion",ANALOGY="analogy",LINK="link";
    private final AnalysisService analysis;
    private final RecommendationRepository repository;
    private final AnalysisWorkRepository work;
    private final AnalysisReviewRepository reviews;
    private final AppUserRepository users;
    private final TopicService topics;
    private final ObjectMapper mapper;
    private final AnalogyRecommendationRepository analogies;
    private final FeatureFlagService features;
    private final RecommendationProperties properties;
    private final AnalogyRunRepository runs;
    private final LinkRecommendationRepository links;
    private final com.example.capstone.analysis.repository.LinkRunRepository linkRuns;
    /**
     * 검사 결과 순(rules.md "노트별 카드 장수와 순서"): ① 조건 목록이 빈 결과 먼저 ② 검사 확신도가 높은 것 먼저 ③ 지금 순서.
     * 정렬이 안정적이라 같은 값은 목록의 원래 순서(가장 새 결과, id)를 지킨다.
     */
    private static final java.util.Comparator<JsonNode> CHECK_ORDER=java.util.Comparator.<JsonNode,Boolean>comparing(row->!row.path("noConditions").asBoolean(true))
            .thenComparing(java.util.Comparator.comparingDouble((JsonNode row)->row.path("checkConfidence").asDouble(1.0)).reversed());
    public RecommendationService(AnalysisService analysis,RecommendationRepository repository,AnalysisWorkRepository work,AnalysisReviewRepository reviews,AppUserRepository users,TopicService topics,ObjectMapper mapper,
            AnalogyRecommendationRepository analogies,FeatureFlagService features,RecommendationProperties properties,AnalogyRunRepository runs,
            LinkRecommendationRepository links,com.example.capstone.analysis.repository.LinkRunRepository linkRuns) {
        this.linkRuns=linkRuns;
        this.analysis=analysis;this.repository=repository;this.work=work;this.reviews=reviews;this.users=users;this.topics=topics;this.mapper=mapper;this.analogies=analogies;this.features=features;this.properties=properties;this.runs=runs;
        this.links=links;
    }
    /** 같은 노트에 끝나지 않은 작업이 있으면 그 작업을 준다. AI가 꺼져 있으면 분석 요청과 같은 503 AI_UNAVAILABLE이다. */
    public RecommendationJobResponse request(UUID user,UUID note) { return get(user,analysis.request(user,note).id()); }
    /** {@link #request}와 같되 비슷한 개념 추천은 켜져 있어도 주지 않는다(MCP 도구). */
    public RecommendationJobResponse requestConclusions(UUID user,UUID note) { return getConclusions(user,analysis.request(user,note).id()); }
    /**
     * 켜진 계정에는 새 결론 추천 최대 {@value #LIMIT}개 뒤에 비슷한 개념 추천 최대 {@value #ANALOGY_LIMIT}개, 연결형 카드 최대 {@value #LINK_LIMIT}개를
     * 각각 가장 새 것부터 준다. outcome도 보이는 종류를 합쳐 정한다. "찾은 연결"이 켜진 계정은 새 결론 추천을 검사 결과 순으로 설정한 장수만큼만 준다.
     */
    @Transactional(readOnly=true)
    public RecommendationJobResponse get(UUID user,UUID id) { return get(user,id,features.analogyEnabled(user),features.linkCardsEnabled(user),features.connectionsHomeEnabled(user)); }
    /** 켜져 있어도 새 결론 추천만 주고 outcome도 그 카드만으로 정한다. 비슷한 개념 카드만 있는 작업이 카드 0개에 RECOMMENDED가 되지 않게 한다. */
    @Transactional(readOnly=true)
    public RecommendationJobResponse getConclusions(UUID user,UUID id) { return get(user,id,false,false,false); }
    /** link가 켜져 있으면 연결형 카드와 실행의 진행 상태(linkStatus, analogyStatus와 같은 규칙)를 준다(docs #92). */
    private RecommendationJobResponse get(UUID user,UUID id,boolean analogy,boolean link,boolean byCheckResult) {
        JsonNode job=repository.job(user,id);if(job==null) throw new ApiException(ErrorCode.NOT_FOUND,"추천 작업을 찾을 수 없습니다.");
        UUID note=UUID.fromString(job.path("noteId").asString());JsonNode effective=job;
        // 물린 작업(#269)도 대체된 작업처럼 같은 노트의 더 새 살아 있는 작업을 따른다. 없으면 자기 상태 그대로이고 카드는 노트 기준이라 이전 카드가 돌아온다.
        if("superseded".equals(text(job,"lifecycleState")) || job.path("retracted").asBoolean(false)) {
            JsonNode newer=repository.newestAfter(user,id);
            if(newer!=null) effective=newer;
            else if(work.rerequested(user,note)) return response(job,"pending",null,List.of(),null);
        }
        String state=text(effective,"lifecycleState");if(state==null) state=legacy(text(effective,"status"));
        return switch(state) {
            case "queued","running" -> response(job,"pending",null,List.of(),null);
            case "succeeded" -> {
                // 진행 상태는 카드보다 먼저 읽는다. completed로 읽었다면 그 실행의 카드는 이미 게시돼 있어 아래에서 읽힌다(카드 게시와 실행 종료는 한 트랜잭션이다).
                // 이어 실행 작업의 값을 따를 때는 그 작업(effective)의 실행을 본다. 예전 작업을 조회하면 그 작업 자신의 실행이다.
                String analogyStatus=analogy?analogyStatus(runs.status(user,UUID.fromString(effective.path("id").asString()))):null;
                String linkStatus=link?analogyStatus(linkRuns.status(user,UUID.fromString(effective.path("id").asString()))):null;
                // 이 작업이 낸 결과가 아니라, 끝난 시점에 이 노트가 근거인 답할 수 있는 추천을 준다(재분석에서 다시 나오지 않아도 근거가 남아 있으면 남는다).
                int limit=byCheckResult?properties.cardLimit():LIMIT;
                List<RecommendationResponse> cards=new java.util.ArrayList<>(forNote(user,note,analogy || link,byCheckResult).stream().limit(limit).map(RecommendationListResponse.Item::card).toList());
                if(analogy) analogies.openFor(user,note,ANALOGY_LIMIT).stream().map(row->item(row,null,ANALOGY).anchoredTo(note).card()).forEach(cards::add);
                if(link) links.openFor(user,note,LINK_LIMIT).stream().map(row->item(row,null,LINK).anchoredTo(note).card()).forEach(cards::add);
                yield response(job,"completed",cards.isEmpty()?NONE:RECOMMENDED,cards,instant(effective,"finishedAt")).withAnalogyStatus(analogyStatus).withLinkStatus(linkStatus);
            }
            // 연속 대체 상한에 걸려 이어 실행하지 않은 작업은 결과 없이 끝난 것으로 본다.
            case "superseded" -> response(job,"completed",NONE,List.of(),instant(effective,"finishedAt"));
            default -> response(job,"completed",FAILED,List.of(),instant(effective,"finishedAt"));
        };
    }
    /** 사용자가 지금 답할 수 있는 추천 전체(사이드바의 노트별 개수와 "발견" 목록). 근거 노트의 주제는 최상위 주제로 올린다. */
    @Transactional(readOnly=true)
    public RecommendationListResponse list(UUID user) {
        boolean analogy=features.analogyEnabled(user),link=features.linkCardsEnabled(user);
        TopicHierarchy hierarchy=new TopicHierarchy(topics.list(user).topics());
        // 같은 노트 쌍에서 이미 최종 답을 받은 주장 수. 화면이 같은 노트 쌍의 묶음에 "이미 답한 연결이 있다"고 알린다(#200)
        var answered=new java.util.HashMap<String,Integer>();
        for(JsonNode row:repository.bridges(user)) {
            String action=row.path("action").asString();
            if((action.equals("understood") || action.equals("known")) && row.path("a").isObject() && row.path("b").isObject())
                answered.merge(pair(row.path("a").path("noteId").asString(),row.path("b").path("noteId").asString()),1,Integer::sum);
        }
        List<JsonNode> open=repository.open(user);
        var items=new java.util.ArrayList<>(open.stream().map(row->item(row,hierarchy,analogy || link?CONCLUSION:null))
                .map(item->item.withAnsweredSameNotes(answered.getOrDefault(pair(item.evidenceA().noteId().toString(),item.evidenceB().noteId().toString()),0))).toList());
        if(analogy) {
            // 같은 종류끼리만 센다. 비슷한 개념 추천의 수가 새 결론 추천의 값에 들어가지 않는다.
            var answeredAnalogy=new java.util.HashMap<String,Integer>();
            for(JsonNode row:analogies.bridges(user)) {
                String action=row.path("action").asString();
                if((action.equals("understood") || action.equals("known")) && row.path("a").isObject() && row.path("b").isObject())
                    answeredAnalogy.merge(pair(row.path("a").path("noteId").asString(),row.path("b").path("noteId").asString()),1,Integer::sum);
            }
            analogies.open(user).stream().map(row->item(row,hierarchy,ANALOGY))
                    .map(item->item.withAnsweredSameNotes(answeredAnalogy.getOrDefault(pair(item.evidenceA().noteId().toString(),item.evidenceB().noteId().toString()),0))).forEach(items::add);
        }
        if(link) {
            // 연결형 카드도 같은 종류끼리만 센다.
            var answeredLink=answeredPairs(links.bridges(user));
            links.open(user).stream().map(row->item(row,hierarchy,LINK))
                    .map(item->item.withAnsweredSameNotes(answeredLink.getOrDefault(pair(item.evidenceA().noteId().toString(),item.evidenceB().noteId().toString()),0))).forEach(items::add);
        }
        if(analogy || link) {
            // 여러 종류를 한 순서로 준다: 가장 새 결과가 나온 순, 같으면 id 순.
            items.sort(java.util.Comparator.comparing(RecommendationListResponse.Item::createdAt).reversed().thenComparing(item->item.id().toString()));
            if(items.size()>RecommendationRepository.OPEN_LIMIT) items.subList(RecommendationRepository.OPEN_LIMIT,items.size()).clear();
        }
        if(!features.connectionsHomeEnabled(user)) return new RecommendationListResponse(items);
        // 목록 자체의 순서는 그대로 두고, 새 결론 추천에만 검사 결과 순의 자리를 붙인다(0부터, 겹치지 않음).
        var shown=new java.util.HashSet<UUID>();
        for(var item:items) if(!ANALOGY.equals(item.kind()) && !LINK.equals(item.kind())) shown.add(item.id());
        var ranked=new java.util.ArrayList<>(open.stream().filter(row->shown.contains(UUID.fromString(row.path("id").asString()))).toList());
        ranked.sort(CHECK_ORDER);
        var ranks=new java.util.HashMap<UUID,Integer>();
        for(int i=0;i<ranked.size();i++) ranks.put(UUID.fromString(ranked.get(i).path("id").asString()),i);
        items.replaceAll(item->ranks.containsKey(item.id())?item.withCheckRank(ranks.get(item.id())):item);
        return new RecommendationListResponse(items,properties.cardLimit());
    }
    /** 같은 노트 쌍에서 최종 답(이해함·알고 있던 내용)을 받은 주장 수. 행은 저장소의 bridges 모양이다. */
    private static java.util.Map<String,Integer> answeredPairs(List<JsonNode> rows) {
        var answered=new java.util.HashMap<String,Integer>();
        for(JsonNode row:rows) {
            String action=row.path("action").asString();
            if((action.equals("understood") || action.equals("known")) && row.path("a").isObject() && row.path("b").isObject())
                answered.merge(pair(row.path("a").path("noteId").asString(),row.path("b").path("noteId").asString()),1,Integer::sum);
        }
        return answered;
    }
    private static String pair(String a,String b) { return a.compareTo(b)<=0?a+"|"+b:b+"|"+a; }
    /** 이 노트가 근거 a나 b인 답할 수 있는 추천. evidenceA가 이 노트가 되게 돌려 둔다. 주제는 채우지 않는다. */
    private List<RecommendationListResponse.Item> forNote(UUID user,UUID note,boolean kinds,boolean byCheckResult) {
        List<JsonNode> rows=new java.util.ArrayList<>(repository.openFor(user,note,Integer.MAX_VALUE));
        if(byCheckResult) rows.sort(CHECK_ORDER);
        return rows.stream().map(row->item(row,null,kinds?CONCLUSION:null)).map(item->item.anchoredTo(note)).toList();
    }
    /**
     * understood는 채택 검토(새로 이해함)로, known도 채택 검토(이미 알던 지식, learning=already_known)로 기록한다.
     * known을 거절로 두면 자격 조건에서 빠져 그래프에 그릴 수 없다. confused는 검토 없이 답만 기록하고,
     * 주제 그래프가 이 기록을 읽어 경로 키워드를 "이해 안 됨"으로 표시한다(#156).
     * 같은 최종 답을 다시 보내면 204이고, 최종 답 뒤에 다른 답을 보내면 409다. confused 뒤에는 최종 답을 받을 수 있다.
     * id는 주장 id(예전 응답의 지문 id도 받는다)이고 답은 주장에 묶인 지문 전부에 적용된다. 주장에 근거가 온전한 결과가 하나도 없으면
     * 어떤 답도 기록하지 않고 409 RECOMMENDATION_STALE이다.
     */
    @Transactional
    public void feedback(UUID user,UUID id,RecommendationFeedbackRequest request) {
        users.lockById(user).orElseThrow(()->new ApiException(ErrorCode.UNAUTHENTICATED,"로그인이 필요합니다."));
        JsonNode result=repository.lockResult(user,id);String kind=CONCLUSION;
        // 비슷한 개념 추천과 연결형 카드의 id는 그 기능이 꺼진 계정에는 없는 추천과 같게 404다.
        if(result==null && features.analogyEnabled(user)) { result=analogies.lockResult(user,id);if(result!=null) kind=ANALOGY; }
        if(result==null && features.linkCardsEnabled(user)) { result=links.lockResult(user,id);if(result!=null) kind=LINK; }
        if(result==null) throw new ApiException(ErrorCode.NOT_FOUND,"추천을 찾을 수 없습니다.");
        // 답은 주장에 붙는다. 지문 id로 와도 그 주장의 답으로 본다 (#200)
        UUID claim=UUID.fromString(result.path("claim_id").asString());
        String answered=switch(kind) { case ANALOGY -> analogies.finalAnswer(user,claim);case LINK -> links.finalAnswer(user,claim);default -> repository.finalAnswer(user,claim); },action=request.action();
        if(answered!=null) { if(answered.equals(action)) return;throw conflict("이미 답한 추천입니다."); }
        // 근거 문장이 지금 본문에서 사라진 추천에는 어떤 답도 기록하지 않는다. 재분석으로 대체됐을 뿐(stale) 문장이 남아 있으면 답할 수 있다.
        if(!result.path("intact").asBoolean())
            throw new ApiException(ErrorCode.RECOMMENDATION_STALE,"근거 문장이 노트에서 사라져 답할 수 없습니다.",java.util.Map.of("freshness","evidence_lost"));
        UUID resultId=UUID.fromString(result.path("id").asString());
        // 비슷한 개념 카드와 연결형 카드의 답은 recommendation_feedback에만 남기고 검토 이벤트(추가 전용, 결과를 가리킴)는 만들지 않는다.
        // 이벤트가 있으면 그 카드가 속한 작업의 노트를 지울 때 외래 키에 막힌다. 후보·검토 API와 받아들인 지식은 이 카드를 읽지 않는다.
        if(CONCLUSION.equals(kind) && !action.equals("confused")) {
            String key="recommendation-feedback:"+claim+":"+action;
            var review=action.equals("understood")?new ReviewEventRequest(0,"accept",null,"new_understanding",null,key):new ReviewEventRequest(0,"accept",null,"already_known",null,key);
            reviews.review(user,resultId,result.path("revision").asInt()+1,review,AiResponseValidator.hash(resultId+":"+key));
        }
        repository.feedback(user,resultId,action);
    }
    /**
     * kind는 비슷한 개념 추천이나 연결형 카드가 켜진 계정에만 주고(그 밖에는 null이라 필드가 빠진다), 비슷한 개념 카드의 내용은 행의 analogy에서,
     * 연결형 카드의 확인 결과는 행의 link에서 읽는다.
     */
    private RecommendationListResponse.Item item(JsonNode row,TopicHierarchy hierarchy,String kind) {
        JsonNode external=row.path("externalKnowledge");
        var knowledge=external.isObject()?new RecommendationResponse.ExternalKnowledge(external.path("summary").asString(),external.path("sourceUrl").asString()):null;
        return new RecommendationListResponse.Item(UUID.fromString(row.path("id").asString()),row.path("revision").asInt(),"current",evidence(row.path("a")),evidence(row.path("b")),knowledge,
                row.path("conclusion").asString(),mapper.treeToValue(row.path("relatedKeywords"),mapper.getTypeFactory().constructCollectionType(List.class,String.class)),
                row.path("status").asString(),hierarchy==null?null:hierarchy.top(row.path("aTopicId")),hierarchy==null?null:hierarchy.top(row.path("bTopicId")),instant(row,"createdAt"),0,
                kind,ANALOGY.equals(kind)?mapper.treeToValue(row.path("analogy"),RecommendationResponse.Analogy.class):null,
                LINK.equals(kind)?mapper.treeToValue(row.path("link"),RecommendationResponse.Link.class):null,null);
    }
    public static RecommendationResponse.Evidence evidence(JsonNode e) {
        return new RecommendationResponse.Evidence(UUID.fromString(e.path("noteId").asString()),e.path("noteTitle").asString(),e.path("noteVersion").asInt(),
                e.path("startOffset").asInt(),e.path("endOffset").asInt(),e.path("quote").asString());
    }
    private RecommendationJobResponse response(JsonNode job,String status,String outcome,List<RecommendationResponse> cards,Instant completed) {
        return new RecommendationJobResponse(UUID.fromString(job.path("id").asString()),UUID.fromString(job.path("noteId").asString()),status,outcome,cards,instant(job,"createdAt"),completed);
    }
    /** 추천 실행의 상태를 응답 값으로 옮긴다: 대기·실행 중은 pending, 끝난 상태(completed·partial·skipped·failed)는 completed, 실행 기록이 없으면 null(필드 없음). */
    private static String analogyStatus(String run) { return run==null?null:run.equals("queued") || run.equals("running")?"pending":"completed"; }
    private static String legacy(String status) { return switch(status) { case "pending" -> "queued";case "running" -> "running";case "succeeded" -> "succeeded";default -> "failed"; }; }
    private static String text(JsonNode node,String key) { return node.path(key).isNull() || node.path(key).isMissingNode()?null:node.path(key).asString(); }
    private static Instant instant(JsonNode node,String key) { String value=text(node,key);return value==null?null:java.time.OffsetDateTime.parse(value).toInstant(); }
    private static ApiException conflict(String message) { return new ApiException(ErrorCode.REVIEW_CONFLICT,message); }
}
