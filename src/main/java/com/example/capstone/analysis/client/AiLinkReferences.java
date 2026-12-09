package com.example.capstone.analysis.client;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import static com.example.capstone.analysis.client.AiResponseValidator.require;

/**
 * 연결형 카드 세 operation에서 스키마로 표현하지 않는 규칙(계약 ai-api.md "연결형 카드 operation"). 문장 구간의 글자 일치는 AiResponseValidator가 먼저 보고,
 * 여기서는 문장 순번과 text·quote 관계, 선별 결과가 요청의 쌍과 같은 순서인지, 카드의 지문·출처·상태·확인 모델의 독립성을 본다.
 */
public final class AiLinkReferences {
    /** 낱말: text를 소문자로 바꿔 이 식으로 찾은 것(처음 나온 순서, 중복 없음). */
    private static final Pattern TERM=Pattern.compile("[A-Za-z][A-Za-z0-9_-]{2,}|[가-힣]{3,}");
    private static final String SEPARATOR="\u001f";
    private AiLinkReferences() { }

    static void sentences(JsonNode request,JsonNode response) {
        int ordinal=0;
        for(var sentence:response.path("sentences")) {
            require(sentence.path("ordinal").asInt()==ordinal++);
            require(sentence.path("text").asString().equals(text(sentence.path("quote").asString())));
            String lower=sentence.path("text").asString().toLowerCase(Locale.ROOT);var seen=new HashSet<String>();
            for(var term:sentence.path("terms")) require(seen.add(term.asString()) && lower.contains(term.asString()));
        }
    }
    static void screenings(JsonNode request,JsonNode response) {
        var pairs=request.path("pairs");var results=response.path("results");
        require(pairs.size()==results.size());
        for(int i=0;i<pairs.size();i++) {
            require(pairs.get(i).path("pairId").equals(results.get(i).path("pairId")));
            boolean useful="useful".equals(results.get(i).path("label").asString());
            require(useful || results.get(i).path("conclusion").asString().isEmpty());
        }
    }
    static void card(JsonNode request,JsonNode response) {
        JsonNode a=request.path("a"),b=request.path("b");
        require(!a.path("noteId").equals(b.path("noteId")) && !a.path("sentenceId").equals(b.path("sentenceId")));
        require(response.path("fingerprint").asString().equals(fingerprint(a.path("sentenceId").asString(),b.path("sentenceId").asString())));
        require(response.path("basisHash").asString().equals(basisHash(a.path("sentenceId").asString(),a.path("text").asString(),b.path("sentenceId").asString(),b.path("text").asString())));
        JsonNode check=response.path("check");
        // 확인 모델은 생성 모델과 달라야 한다. 같으면 그 판정을 쓰지 않는다.
        if(check.isObject()) require(!check.path("model").equals(response.path("meta").path("model")));
        String status=response.path("status").asString();var reasons=response.path("reasons");var sources=response.path("sources");
        switch(status) {
            case "ready" -> require(reasons.isEmpty() && !sources.isEmpty() && check.isObject());
            case "held" -> require(!reasons.isEmpty() && sources.isEmpty() && response.path("warnings").isEmpty());
            case "known" -> require(reasons.size()==1 && "same_as_note".equals(reasons.get(0).asString()) && sources.isEmpty() && response.path("warnings").isEmpty());
            default -> require(false);
        }
        Set<String> urls=new HashSet<>();boolean partly=false;
        for(var source:sources) {
            String url=source.path("sourceUrl").asString();require(AiReferenceValidator.safeUrl(url) && urls.add(url));
            boolean yes="yes".equals(source.path("support").asString());require(!(yes && partly));partly|=!yes;
        }
        var codes=new HashSet<String>();for(var reason:reasons) require(codes.add(reason.asString()));
        var warnings=new HashSet<String>();for(var warning:response.path("warnings")) require(warnings.add(warning.asString()));
    }

    /** 문장 text: quote에서 **·__·`를 지우고 앞뒤 공백을 뺀 글. */
    public static String text(String quote) { return quote.replace("**","").replace("__","").replace("`","").strip(); }
    /** text의 낱말(소문자, 처음 나온 순서, 중복 없음). */
    public static List<String> terms(String text) {
        var out=new LinkedHashSet<String>();var matcher=TERM.matcher(text.toLowerCase(Locale.ROOT));
        while(matcher.find()) out.add(matcher.group());
        return new ArrayList<>(out);
    }
    /** 쌍 지문: SHA-256("link-pair-1" 0x1F 작은 sentenceId 0x1F 큰 sentenceId). a·b 순서와 무관하다. */
    public static String fingerprint(String first,String second) {
        boolean ordered=first.compareTo(second)<=0;
        return AiResponseValidator.hash("link-pair-1"+SEPARATOR+(ordered?first:second)+SEPARATOR+(ordered?second:first));
    }
    /** 근거 해시: SHA-256("link-basis-1" 0x1F sentenceId가 작은 쪽의 text 0x1F 큰 쪽의 text). */
    public static String basisHash(String firstId,String firstText,String secondId,String secondText) {
        boolean ordered=firstId.compareTo(secondId)<=0;
        return AiResponseValidator.hash("link-basis-1"+SEPARATOR+(ordered?firstText:secondText)+SEPARATOR+(ordered?secondText:firstText));
    }
    /** 문장 id: 같은 노트·같은 키워드·같은 text면 같은 값이다. */
    public static java.util.UUID sentenceId(java.util.UUID note,String keyword,String text) {
        return java.util.UUID.nameUUIDFromBytes(("link-sentence-1"+SEPARATOR+note+SEPARATOR+keyword+SEPARATOR+text).getBytes(StandardCharsets.UTF_8));
    }
}
