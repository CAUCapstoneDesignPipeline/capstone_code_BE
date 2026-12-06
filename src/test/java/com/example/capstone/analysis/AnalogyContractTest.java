package com.example.capstone.analysis;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiOperation;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.client.AiSchemaValidator;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 스키마 사본(ai/analogy-schemas.json)과 응답 검증이 계약(docs api/ai-openapi.yaml의 다섯 경로 예시)과 맞는지.
 * 예시 요청·응답은 통과하고, docs tools/validate-design.py가 거절하는 음성 예시는 여기서도 거절한다.
 */
class AnalogyContractTest {
    private final JsonMapper mapper=JsonMapper.builder().build();
    private final AiSchemaValidator schemas=new AiSchemaValidator(mapper);
    private final AiResponseValidator validator=new AiResponseValidator(schemas);

    @Test void contractExamplesPassSchemaAndReferenceChecks() throws Exception {
        for(AiOperation operation:new AiOperation[]{AiOperation.ANALOGY_PARAGRAPHS,AiOperation.ANALOGY_HYPOTHESES,AiOperation.ANALOGY_RANKINGS,AiOperation.ANALOGY_MAPPINGS,AiOperation.ANALOGY_VERIFICATIONS}) {
            JsonNode fixture=fixture(operation);
            schemas.validate(operation.requestSchema(),fixture.path("request"));
            validator.validateRequest(fixture.path("request"));
            validator.validate(operation,fixture.path("request"),fixture.path("response"));
        }
        var mapping=fixture(AiOperation.ANALOGY_MAPPINGS);
        validator.validate(AiOperation.ANALOGY_MAPPINGS,mapping.path("request"),mapping.path("responseNone"));
    }
    @Test void segmentRejectsChangedSpansLinesAndLengths() throws Exception {
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->paragraph(r).put("quote","## 다른 제목"));
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->paragraph(r).put("startOffset",7).put("quote","🧵"));     // surrogate 중간
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->paragraph(r).put("endLine",paragraph(r).path("endLine").asInt()+1));
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->paragraph(r).put("charCount",79));
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->paragraph(r).put("embeddingText","가".repeat(2001)));
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->paragraph(r).put("embeddingText","다른 제목 > 프레임 길이 상한\n"+paragraph(r).path("text").asString()));
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->paragraph(r).put("charCount",paragraph(r).path("charCount").asInt()+1));
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->((ObjectNode)r.path("meta")).put("profileVersion","other-profile"));
        rejectResponse(AiOperation.ANALOGY_PARAGRAPHS,r->((ObjectNode)r.path("context")).put("noteVersion",4));
    }
    @Test void hypothesesRejectUnknownTopicsAndMissingParagraphs() throws Exception {
        rejectResponse(AiOperation.ANALOGY_HYPOTHESES,r->((ObjectNode)r.path("hypotheses").get(0).path("analogs").get(0)).put("topic","알고리즘"));
        rejectResponse(AiOperation.ANALOGY_HYPOTHESES,r->((ArrayNode)r.path("hypotheses")).removeAll());
        rejectResponse(AiOperation.ANALOGY_HYPOTHESES,r->((ObjectNode)r.path("hypotheses").get(0)).put("status","failed"));      // failed인데 글이 있다
        rejectRequest(AiOperation.ANALOGY_HYPOTHESES,q->{ var p=(ArrayNode)q.path("paragraphs");var one=p.get(0);for(int i=0;i<8;i++) p.add(one.deepCopy()); });
        rejectRequest(AiOperation.ANALOGY_HYPOTHESES,q->q.set("note",fixture(AiOperation.ANALOGY_PARAGRAPHS).path("request").path("note")));
    }
    @Test void rankingsRejectForeignOrDuplicatedCandidates() throws Exception {
        rejectResponse(AiOperation.ANALOGY_RANKINGS,r->((ArrayNode)r.path("rankings").get(0).path("ranked")).set(0,"00000000-0000-4000-8000-000000000000"));
        rejectResponse(AiOperation.ANALOGY_RANKINGS,r->{ var ranked=(ArrayNode)r.path("rankings").get(0).path("ranked");ranked.addAll(ranked.deepCopy()); });
        rejectRequest(AiOperation.ANALOGY_RANKINGS,q->((ObjectNode)q.path("queries").get(0).path("candidates").get(0)).put("text","가".repeat(701)));
        rejectRequest(AiOperation.ANALOGY_RANKINGS,q->{ var c=(ArrayNode)q.path("queries").get(0).path("candidates");var copy=c.deepCopy();for(int i=0;i<25;i++) c.addAll(copy.deepCopy()); });
    }
    @Test void mappingsRejectEvidenceThatIsNotTheParagraphsOwnSingleLine() throws Exception {
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->item(r).put("quote","LLM이 고쳐 쓴 근거"));
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->((ObjectNode)r.path("card").path("items").get(0)).set("bEvidence",item(r).deepCopy()));     // b 근거가 a 노트
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->item(r).put("startOffset",0).put("endOffset",8).put("quote","# 이더넷 🧵"));     // 문단 밖
        var a=fixture(AiOperation.ANALOGY_MAPPINGS).path("request").path("a");
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->item(r).put("startOffset",a.path("startOffset").asInt()).put("endOffset",a.path("endOffset").asInt()).put("quote",a.path("quote").asString()));   // 여러 줄
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->{ ((ArrayNode)r.path("card").path("items")).remove(2);((ArrayNode)r.path("card").path("items")).remove(1); });   // 대응 항목 둘 미만
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->((ObjectNode)r.path("card")).put("difference",""));
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->((ObjectNode)r.path("card").path("items").get(0)).remove("bEvidence"));
        rejectResponse(AiOperation.ANALOGY_MAPPINGS,r->r.put("noneReason","declined"));
        var mapping=fixture(AiOperation.ANALOGY_MAPPINGS);ObjectNode none=(ObjectNode)mapping.path("responseNone").deepCopy();none.putNull("noneReason");
        assertThrows(AiCallException.class,()->validator.validate(AiOperation.ANALOGY_MAPPINGS,mapping.path("request"),none));
    }
    @Test void verificationNeedsAnotherModelAndConsistentVerdicts() throws Exception {
        var verify=fixture(AiOperation.ANALOGY_VERIFICATIONS);
        rejectResponse(AiOperation.ANALOGY_VERIFICATIONS,r->((ObjectNode)r.path("meta")).set("model",verify.path("request").path("generationProvenance").get(0).path("model")));   // prompt만 달라서는 안 된다
        rejectResponse(AiOperation.ANALOGY_VERIFICATIONS,r->((ArrayNode)r.path("itemVerdicts")).remove(2));
        rejectResponse(AiOperation.ANALOGY_VERIFICATIONS,r->((ObjectNode)r.path("itemVerdicts").get(0)).put("outcome","fail"));     // overall이 판정과 맞지 않는다
        rejectRequest(AiOperation.ANALOGY_VERIFICATIONS,q->q.remove("generationProvenance"));
        ObjectNode fail=(ObjectNode)verify.path("response").deepCopy();((ObjectNode)fail.path("itemVerdicts").get(0)).put("outcome","fail");fail.put("overall","fail");
        validator.validate(AiOperation.ANALOGY_VERIFICATIONS,verify.path("request"),fail);
    }

    private interface Mutation { void apply(ObjectNode node) throws Exception; }
    private void rejectResponse(AiOperation operation,Mutation mutation) throws Exception {
        JsonNode fixture=fixture(operation);ObjectNode response=(ObjectNode)fixture.path("response").deepCopy();mutation.apply(response);
        assertThrows(AiCallException.class,()->validator.validate(operation,fixture.path("request"),response),response.toString());
    }
    private void rejectRequest(AiOperation operation,Mutation mutation) throws Exception {
        ObjectNode request=(ObjectNode)fixture(operation).path("request").deepCopy();mutation.apply(request);
        assertThrows(AiCallException.class,()->schemas.validate(operation.requestSchema(),request));
    }
    private static ObjectNode paragraph(JsonNode response) { return (ObjectNode)response.path("paragraphs").get(0); }
    private static ObjectNode item(JsonNode response) { return (ObjectNode)response.path("card").path("items").get(0).path("aEvidence"); }
    private JsonNode fixture(AiOperation operation) throws Exception {
        try(var in=getClass().getResourceAsStream("/ai-contract/operations/"+operation.name().toLowerCase()+".json")) { return mapper.readTree(in); }
    }
}
