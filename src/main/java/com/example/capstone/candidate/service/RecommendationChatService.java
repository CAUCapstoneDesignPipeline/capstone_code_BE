package com.example.capstone.candidate.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.config.AiFeatureGate;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.repository.AnalogyRecommendationRepository;
import com.example.capstone.analysis.repository.LinkRecommendationRepository;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.candidate.dto.request.RecommendationChatRequest;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.service.FeatureFlagService;

/**
 * 추천 카드를 배경 자료로 AI 챗봇과 여러 턴 대화한다. 대화는 저장하지 않는다(FE가 매번 전체 대화를 보낸다).
 * 첫 글자 전의 오류는 HTTP 오류로, 글이 나온 뒤의 오류는 SSE error 이벤트로 알린다.
 * 비슷한 개념 카드와 연결형 카드는 같은 경로를 쓰고 BE가 카드로 배경 자료를 채운다. 그 기능이 이 사용자에게 꺼져 있으면 그 카드의 id는 없는 추천과 같게 404다.
 */
@Service
public class RecommendationChatService {
    /** 한 응답 스트림의 최대 길이. AI 요청별 시간 제한보다 길게 둔다. */
    static final long STREAM_TIMEOUT_MS=180_000;
    private final RecommendationRepository repository;
    private final AnalogyRecommendationRepository analogies;
    private final LinkRecommendationRepository links;
    private final FeatureFlagService features;
    private final AiHttpClient client;
    private final ObjectMapper mapper;
    private final ChatRelay relay;
    private final AiFeatureGate gate;
    private final AiPipelineConfiguration configuration;
    public RecommendationChatService(RecommendationRepository repository,AnalogyRecommendationRepository analogies,FeatureFlagService features,AiHttpClient client,ObjectMapper mapper,AiFeatureGate gate,AiPipelineConfiguration configuration,
            LinkRecommendationRepository links) {
        this.repository=repository;this.analogies=analogies;this.links=links;this.features=features;this.client=client;this.mapper=mapper;this.relay=new ChatRelay(mapper);this.gate=gate;this.configuration=configuration;
    }
    public SseEmitter chat(UUID user,UUID recommendation,RecommendationChatRequest request) {
        JsonNode card=repository.chatCard(user,recommendation);
        if(card==null && features.analogyEnabled(user)) card=analogies.chatCard(user,recommendation);
        if(card==null && features.linkCardsEnabled(user)) card=links.chatCard(user,recommendation);
        if(card==null) throw new ApiException(ErrorCode.NOT_FOUND,"추천을 찾을 수 없습니다.");
        if(!client.configured()) throw unavailable("NOT_DEPLOYED");
        // 분석과 같은 끄기 수단(release 승인·suspension 파일·응답 불일치 격리)을 따른다.
        if(!gate.allowed() || configuration.quarantined()) throw unavailable("MISCONFIGURED");
        AiHttpClient.ChatResponse response;
        try { response=client.chat(payload(card,request)); }
        catch(AiCallException failure) { throw failure.reason()==AiCallException.Reason.INPUT_LIMIT?tooLarge():unavailable(failure.reason()==AiCallException.Reason.TIMEOUT?"TIMEOUT":"UNAVAILABLE"); }
        if(response.status()!=200) throw switch(response.status()) {
            case 413 -> tooLarge();
            case 429 -> unavailable("BUSY");
            case 503 -> unavailable("SERVICE_UNAVAILABLE".equals(response.errorCode())?"CHAT_DISABLED":"UNAVAILABLE");
            default -> unavailable("UNAVAILABLE");
        };
        SseEmitter emitter=new SseEmitter(STREAM_TIMEOUT_MS);
        Runnable close=()->{ try { response.body().close(); } catch(IOException ignored) { } };
        emitter.onTimeout(close);emitter.onError(failure->close.run());emitter.onCompletion(close);
        Thread.ofVirtual().name("recommendation-chat").start(()->{
            try { relay.relay(response.body(),request.conversationId().toString(),(event,data)->emitter.send(SseEmitter.event().name(event).data(data)));emitter.complete(); }
            catch(IOException | RuntimeException disconnected) { close.run();emitter.completeWithError(disconnected); }
        });
        return emitter;
    }
    private ObjectNode payload(JsonNode card,RecommendationChatRequest request) {
        ObjectNode body=mapper.createObjectNode();body.put("conversationId",request.conversationId().toString());body.put("stream",true);
        ObjectNode knowledge=body.putObject("knowledge");
        if(card.path("analogy").asBoolean()) analogyKnowledge(knowledge,card);
        else if(card.path("link").asBoolean()) linkKnowledge(knowledge,card);
        else conclusionKnowledge(knowledge,card);
        var messages=body.putArray("messages");
        for(var message:request.messages()) messages.addObject().put("role",message.role()).put("content",message.content());
        return body;
    }
    private void conclusionKnowledge(ObjectNode knowledge,JsonNode card) {
        var keywords=new ArrayList<String>();card.path("keywords").forEach(k->keywords.add(k.asString()));
        knowledge.put("newKeyword",cut(keywords.isEmpty()?"추천":keywords.getLast(),200));
        knowledge.put("conclusion",cut(card.path("conclusion").asString(),2000));
        var evidence=knowledge.putArray("evidence");String[] labels={"A","B"};int index=0;
        for(JsonNode item:card.path("evidence")) {
            if(index>=labels.length) break;
            String keyword=keywords.isEmpty()?"":index==0?keywords.getFirst():keywords.getLast();
            evidence.addObject().put("label",labels[index++]).put("keyword",cut(keyword,200)).put("note",cut(item.path("noteTitle").asString(),200)).put("text",cut(item.path("quote").asString(),2000));
        }
        knowledge.putArray("external");
    }
    /**
     * 비슷한 개념 카드의 배경 자료. 결론 자리에 공통 발상과 다른 점을, 근거 자리에 앞의 대응 항목 두 개의 양쪽 근거를 항목 이름과 함께 넣는다.
     * 필수 칸 newKeyword에는 두 문단의 가장 안쪽 제목을 " ↔ "로 이어 넣고, 제목이 없는 쪽은 노트 제목을 쓴다. 내부 /chat 계약은 바꾸지 않는다.
     */
    private void analogyKnowledge(ObjectNode knowledge,JsonNode card) {
        knowledge.put("newKeyword",cut(heading(card.path("headingPathA"),card.path("noteTitleA").asString())+" ↔ "+heading(card.path("headingPathB"),card.path("noteTitleB").asString()),200));
        knowledge.put("conclusion",cut(card.path("idea").asString()+"\n다른 점: "+card.path("difference").asString(),2000));
        var evidence=knowledge.putArray("evidence");
        int count=0;
        for(JsonNode item:card.path("items")) {
            if(count++>=2) break;
            evidence.addObject().put("label","A").put("keyword",cut(item.path("itemA").asString(),200)).put("note",cut(card.path("noteTitleA").asString(),200)).put("text",cut(item.path("quoteA").asString(),2000));
            evidence.addObject().put("label","B").put("keyword",cut(item.path("itemB").asString(),200)).put("note",cut(card.path("noteTitleB").asString(),200)).put("text",cut(item.path("quoteB").asString(),2000));
        }
        knowledge.putArray("external");
    }
    /**
     * 연결형 카드의 배경 자료. 결론 자리에 결론을, 근거 자리에 두 문장을, 외부 자리에 첫 웹 출처를 넣는다.
     * 저장한 카드에 키워드가 없어 newKeyword에는 두 노트 제목을 " ↔ "로 이어 넣고 근거의 keyword는 비운다. 내부 /chat 계약은 바꾸지 않는다.
     */
    private void linkKnowledge(ObjectNode knowledge,JsonNode card) {
        String titleA=card.path("noteTitleA").asString(),titleB=card.path("noteTitleB").asString();
        knowledge.put("newKeyword",cut(titleA+" ↔ "+titleB,200));
        knowledge.put("conclusion",cut(card.path("conclusion").asString(),2000));
        var evidence=knowledge.putArray("evidence");
        evidence.addObject().put("label","A").put("keyword","").put("note",cut(titleA,200)).put("text",cut(card.path("quoteA").asString(),2000));
        evidence.addObject().put("label","B").put("keyword","").put("note",cut(titleB,200)).put("text",cut(card.path("quoteB").asString(),2000));
        var external=knowledge.putArray("external");
        JsonNode source=card.path("externalKnowledge");
        if(source.isObject()) external.addObject().put("url",source.path("sourceUrl").asString()).put("quote",cut(source.path("summary").asString(),600));
    }
    private static String heading(JsonNode path,String noteTitle) { return path.isArray() && !path.isEmpty()?path.get(path.size()-1).asString():noteTitle; }
    private static String cut(String value,int max) { return value.codePointCount(0,value.length())<=max?value:value.substring(0,value.offsetByCodePoints(0,max)); }
    private static ApiException unavailable(String reason) { return new ApiException(ErrorCode.AI_UNAVAILABLE,"챗봇을 지금 사용할 수 없습니다.",Map.of("reason",reason)); }
    private static ApiException tooLarge() { return new ApiException(ErrorCode.CHAT_INPUT_TOO_LARGE,"대화가 너무 깁니다. 새 대화로 다시 시작해 주세요."); }
}
