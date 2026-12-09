package com.example.capstone.analysis;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiLinkReferences;
import com.example.capstone.analysis.client.AiOperation;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.client.AiSchemaValidator;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 스키마 사본(ai/link-schemas.json)과 응답 검증이 연결형 카드 계약(docs api/examples/link-cards, manifest.json의 예시 전부)과 맞는지.
 * 예시 요청·응답은 통과하고, BE가 그 응답만 버려야 하는 경우(지문·확인 모델·출처·상태 규칙)는 거절한다.
 */
class LinkContractTest {
    private final JsonMapper mapper=JsonMapper.builder().build();
    private final AiSchemaValidator schemas=new AiSchemaValidator(mapper);
    private final AiResponseValidator validator=new AiResponseValidator(schemas);

    @Test void everyManifestExamplePassesItsSchemaAndChecks() throws Exception {
        JsonNode manifest=example("manifest.json");int checked=0;
        for(JsonNode entry:manifest.path("examples")) {
            JsonNode value=example(entry.path("file").asString());
            if(entry.path("schema").asString().equals("AiError")) {
                // 오류 본문은 스키마 사본에 없다. AiHttpClient가 읽는 code만 본다(WEB_SEARCH_UNAVAILABLE은 다시 보내지 않는다).
                assertEquals(503,entry.path("status").asInt());assertFalse(value.path("error").path("code").asString().isEmpty());checked++;continue;
            }
            schemas.validate(entry.path("schema").asString().replaceFirst("^Ai",""),value);
            if(entry.has("request")) {
                JsonNode request=example(entry.path("request").asString());
                validator.validateRequest(request);
                validator.validate(operation(entry.path("operationId").asString()),request,value);
            }
            checked++;
        }
        assertEquals(manifest.path("examples").size(),checked);
    }
    @Test void sentenceIdsTermsAndFingerprintsFollowTheContract() throws Exception {
        JsonNode sentences=example("sentences-response.json");
        for(JsonNode s:sentences.path("sentences")) {
            assertEquals(s.path("text").asString(),AiLinkReferences.text(s.path("quote").asString()));
            assertEquals(strings(s.path("terms")),AiLinkReferences.terms(s.path("text").asString()));
        }
        JsonNode request=example("card-request.json"),response=example("card-response-ready.json");
        String a=request.path("a").path("sentenceId").asString(),b=request.path("b").path("sentenceId").asString();
        assertEquals(response.path("fingerprint").asString(),AiLinkReferences.fingerprint(a,b));
        assertEquals(response.path("fingerprint").asString(),AiLinkReferences.fingerprint(b,a),"a·b 순서와 무관하다");
        assertEquals(response.path("basisHash").asString(),AiLinkReferences.basisHash(b,request.path("b").path("text").asString(),a,request.path("a").path("text").asString()));
        var note=java.util.UUID.randomUUID();
        assertEquals(AiLinkReferences.sentenceId(note,"재전송","글"),AiLinkReferences.sentenceId(note,"재전송","글"));
        assertNotEquals(AiLinkReferences.sentenceId(note,"재전송","글"),AiLinkReferences.sentenceId(note,"재전송","다른 글"));
    }
    @Test void cardResponsesThatBreakTheContractAreRejected() throws Exception {
        rejectCard(r->((ObjectNode)r.path("check")).set("model",r.path("meta").path("model")));          // 확인 모델이 생성 모델과 같다
        rejectCard(r->r.put("basisHash","0".repeat(64)));
        rejectCard(r->((ObjectNode)r.path("sources").get(0)).put("sourceUrl","http://169.254.169.254/latest"));
        rejectCard(r->((ArrayNode)r.path("sources")).removeAll());                                           // ready인데 출처가 없다
        rejectCard(r->((ArrayNode)r.path("reasons")).add("off_topic"));                                       // ready인데 이유가 있다
        rejectCard(r->{ ((ObjectNode)r.path("sources").get(0)).put("support","partly");((ObjectNode)r.path("sources").get(1)).put("support","yes"); });   // yes가 partly 뒤에 온다
        rejectCard(r->((ObjectNode)r.path("context")).put("noteVersion",9));
        rejectCard(r->((ObjectNode)r.path("meta")).put("profileVersion","other-profile"));
    }
    @Test void screeningsKeepTheRequestOrderAndSentencesTheirQuotes() throws Exception {
        JsonNode screen=example("screen-request.json");
        ObjectNode swapped=(ObjectNode)example("screen-response.json").deepCopy();
        var results=(ArrayNode)swapped.path("results");var first=results.get(0).deepCopy();results.set(0,results.get(1).deepCopy());results.set(1,first);
        assertThrows(AiCallException.class,()->validator.validate(AiOperation.LINK_SCREENINGS,screen,swapped));
        ObjectNode vague=(ObjectNode)example("screen-response.json").deepCopy();((ObjectNode)vague.path("results").get(1)).put("conclusion","선별 메모");
        assertThrows(AiCallException.class,()->validator.validate(AiOperation.LINK_SCREENINGS,screen,vague));
        JsonNode sentences=example("sentences-request.json");
        ObjectNode moved=(ObjectNode)example("sentences-response.json").deepCopy();((ObjectNode)moved.path("sentences").get(0)).put("startOffset",23);
        assertThrows(AiCallException.class,()->validator.validate(AiOperation.LINK_SENTENCES,sentences,moved));
        ObjectNode rewritten=(ObjectNode)example("sentences-response.json").deepCopy();((ObjectNode)rewritten.path("sentences").get(1)).put("text","클라이언트는 응답이 늦으면 요청을 다시 보낸다.");
        assertThrows(AiCallException.class,()->validator.validate(AiOperation.LINK_SENTENCES,sentences,rewritten));
    }

    private interface Mutation { void apply(ObjectNode node) throws Exception; }
    private void rejectCard(Mutation mutation) throws Exception {
        JsonNode request=example("card-request.json");ObjectNode response=(ObjectNode)example("card-response-ready.json").deepCopy();mutation.apply(response);
        assertThrows(AiCallException.class,()->validator.validate(AiOperation.LINK_CARDS,request,response),response.toString());
    }
    private static AiOperation operation(String id) {
        return switch(id) {
            case "extractLinkSentences" -> AiOperation.LINK_SENTENCES;
            case "screenLinkPairs" -> AiOperation.LINK_SCREENINGS;
            case "generateLinkCard" -> AiOperation.LINK_CARDS;
            default -> throw new IllegalArgumentException(id);
        };
    }
    private static List<String> strings(JsonNode array) { var out=new java.util.ArrayList<String>();array.forEach(v->out.add(v.asString()));return out; }
    private JsonNode example(String file) throws Exception {
        try(var in=getClass().getResourceAsStream("/ai-contract/link-cards/"+file)) { return mapper.readTree(in); }
    }
}
