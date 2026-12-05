package com.example.capstone.analysis.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import static com.example.capstone.analysis.client.AiResponseValidator.require;

/**
 * 비슷한 개념 추천 다섯 요청에서 스키마로 표현하지 않는 규칙(계약 ai-api.md "BE 검증"). 원문 구간의 글자 일치와 문서 값 일치는
 * AiResponseValidator가 먼저 보고, 여기서는 문단 구간의 줄 규칙, id 집합, 근거가 문단 안의 한 줄인지, 검사 모델의 독립성을 본다.
 */
final class AiAnalogyReferences {
    private AiAnalogyReferences() { }

    static void paragraphs(JsonNode request,JsonNode response) {
        String body=request.path("note").path("body").asString();int end=0,ordinal=0;
        for(var p:response.path("paragraphs")) {
            int start=p.path("startOffset").asInt(),stop=p.path("endOffset").asInt();String quote=p.path("quote").asString(),text=p.path("text").asString();
            require(p.path("ordinal").asInt()==ordinal++ && p.path("part").asInt()<p.path("parts").asInt() && end<=start && stop<=body.length());
            // 줄 단위 구간: 줄의 처음에서 시작해 줄의 끝에서 끝나고, 끝의 줄바꿈은 넣지 않는다.
            require((start==0 || AnalogyText.lineBreak(body.charAt(start-1))) && (stop==body.length() || AnalogyText.lineBreak(body.charAt(stop))));
            require(!quote.isEmpty() && !AnalogyText.lineBreak(quote.charAt(quote.length()-1)));
            int line=AnalogyText.lineBreaks(body,0,start)+1;
            require(p.path("startLine").asInt()==line && p.path("endLine").asInt()==line+AnalogyText.lineBreaks(quote,0,quote.length()));
            require(p.path("embeddingText").asString().equals(AnalogyText.embeddingText(strings(p.path("headingPath")),text)));
            require(p.path("charCount").asInt()==AnalogyText.nonspace(text));
            end=stop;
        }
    }

    static void hypotheses(JsonNode request,JsonNode response) {
        require(ids(request.path("paragraphs"),"paragraphId").equals(ids(response.path("hypotheses"),"paragraphId")));
        Set<String> topics=new HashSet<>();
        for(var topic:request.path("otherTopics")) require(topics.add(topic.asString()));
        require(!topics.contains(request.path("topicName").asString()));
        for(var hypothesis:response.path("hypotheses")) {
            Set<String> seen=new HashSet<>();
            for(var analog:hypothesis.path("analogs")) require(topics.contains(analog.path("topic").asString()) && seen.add(analog.path("topic").asString()));
            require("generated".equals(hypothesis.path("status").asString()) || hypothesis.path("summary").asString().isEmpty() && hypothesis.path("analogs").isEmpty());
        }
    }

    static void rankings(JsonNode request,JsonNode response) {
        Map<String,Set<String>> allowed=new HashMap<>();
        for(var query:request.path("queries")) allowed.put(query.path("paragraphId").asString(),ids(query.path("candidates"),"candidateId"));
        require(allowed.keySet().equals(ids(response.path("rankings"),"paragraphId")) && allowed.size()==request.path("queries").size());
        for(var ranking:response.path("rankings")) {
            Set<String> ranked=new HashSet<>();
            for(var id:ranking.path("ranked")) require(allowed.get(ranking.path("paragraphId").asString()).contains(id.asString()) && ranked.add(id.asString()));
            require("ranked".equals(ranking.path("status").asString()) || ranked.isEmpty());
        }
    }

    static void mapping(JsonNode request,JsonNode response) {
        pair(request);
        JsonNode card=response.path("card");boolean isCard="card".equals(response.path("status").asString());
        require(isCard==card.isObject() && isCard==response.path("noneReason").isNull());
        if(isCard) card(request,card);
    }

    /** 검사 모델은 대응을 쓴 모델과 달라야 한다(지시문만 다른 것은 안 된다). overall은 판정들과 맞아야 한다. */
    static void verification(JsonNode request,JsonNode response) {
        pair(request);card(request,request.path("card"));
        require(ids(request.path("card").path("items"),"itemRef").equals(ids(response.path("itemVerdicts"),"itemRef")));
        for(var generation:request.path("generationProvenance")) require(!generation.path("model").equals(response.path("meta").path("model")));
        List<String> outcomes=new ArrayList<>(List.of(response.path("ideaVerdict").path("outcome").asString(),response.path("differenceVerdict").path("outcome").asString()));
        for(var verdict:response.path("itemVerdicts")) outcomes.add(verdict.path("outcome").asString());
        String overall=outcomes.stream().allMatch("pass"::equals)?"pass":outcomes.contains("fail")?"fail":"uncertain";
        require(overall.equals(response.path("overall").asString()));
    }

    /** a는 context의 노트, b는 다른 노트이고 documents는 그 두 노트다. */
    private static void pair(JsonNode request) {
        String a=request.path("a").path("noteId").asString(),b=request.path("b").path("noteId").asString();
        require(a.equals(request.path("context").path("noteId").asString()) && !a.equals(b));
        require(ids(request.path("documents"),"noteId").equals(Set.of(a,b)));
    }

    /** 근거는 그 쪽 문단 구간 안에 있고 한 줄이다. 원문과의 글자 일치는 AiResponseValidator가 본다. */
    private static void card(JsonNode request,JsonNode card) {
        ids(card.path("items"),"itemRef");
        for(var item:card.path("items")) for(String side:new String[]{"a","b"}) {
            JsonNode paragraph=request.path(side),evidence=item.path(side+"Evidence");String quote=evidence.path("quote").asString();
            require(evidence.path("noteId").equals(paragraph.path("noteId")));
            require(paragraph.path("startOffset").asInt()<=evidence.path("startOffset").asInt() && evidence.path("endOffset").asInt()<=paragraph.path("endOffset").asInt());
            require(quote.indexOf('\n')<0 && quote.indexOf('\r')<0);
        }
    }

    private static Set<String> ids(JsonNode array,String key) { return AiReferenceValidator.ids(array,key); }
    private static List<String> strings(JsonNode array) { var values=new ArrayList<String>();array.forEach(v->values.add(v.asString()));return values; }
}
