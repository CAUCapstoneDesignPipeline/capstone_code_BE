package com.example.capstone.analysis.client;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import static com.example.capstone.analysis.client.AiResponseValidator.require;

/** Semantic references are not expressible in the exported structural JSON schemas. */
final class AiReferenceValidator {
    private AiReferenceValidator() { }
    static void validate(AiOperation operation, JsonNode request, JsonNode response) {
        Set<String> evidence=ids(request.path("evidence"),"evidenceId");
        switch(operation) {
            case EXTRACT -> {
                Set<String> concepts=ids(response.path("concepts"),"ref");
                Set<String> refs=ids(response.path("evidence"),"ref");
                ids(response.path("relations"),"ref");
                Set<String> types=ids(request.path("policy").path("relationTypes"),"code");
                for(var relation:response.path("relations")) {
                    member(concepts,relation.path("sourceRef")); member(concepts,relation.path("targetRef"));
                    member(types,relation.path("typeCode")); subset(refs,relation.path("evidenceRefs"));
                }
            }
            case MERGE -> require(ids(request.path("pairs"),"pairId").equals(ids(response.path("decisions"),"pairId")));
            case BRIDGES -> require(ids(request.path("pairs"),"pairId").equals(ids(response.path("verdicts"),"pairId")));
            case EDGES -> require(ids(request.path("edges"),"edgeId").equals(ids(response.path("verdicts"),"edgeId")));
            case EXPLAIN -> claims(response.path("explanation"),evidence);
            case VERIFY_EXPLANATION -> {
                claims(request.path("explanation"),evidence);
                require(ids(request.path("explanation").path("claims"),"claimRef").equals(ids(response.path("claimVerdicts"),"claimRef")));
                for(var verdict:response.path("claimVerdicts")) subset(evidence,verdict.path("evidenceIds"));
            }
            case FACTS -> ids(response.path("facts"),"factId");
            case DERIVE -> derivations(request,response);
            case LINKS -> links(request,response);
            case EMBEDDINGS -> ids(request.path("items"),"itemId");
            case EXTERNAL_KNOWLEDGE -> external(request,response);
            case ANALOGY_PARAGRAPHS -> AiAnalogyReferences.paragraphs(request,response);
            case ANALOGY_HYPOTHESES -> AiAnalogyReferences.hypotheses(request,response);
            case ANALOGY_RANKINGS -> AiAnalogyReferences.rankings(request,response);
            case ANALOGY_MAPPINGS -> AiAnalogyReferences.mapping(request,response);
            case ANALOGY_VERIFICATIONS -> AiAnalogyReferences.verification(request,response);
            case LINK_SENTENCES -> AiLinkReferences.sentences(request,response);
            case LINK_SCREENINGS -> AiLinkReferences.screenings(request,response);
            case LINK_CARDS -> AiLinkReferences.card(request,response);
        }
        // 생성과 검증의 모델·프롬프트가 모두 같은 경우 독립 검증으로 승격하지 않는다.
        for(var generation:request.path("generationProvenance")) require(!generation.path("model").equals(response.path("meta").path("model"))
                || !generation.path("promptVersion").equals(response.path("meta").path("promptVersion")));
        // 이 단계에 제공된 근거만 참조할 수 있다.
        if(!evidence.isEmpty()) walkEvidenceReferences(request,evidence);
    }
    static void request(JsonNode request) {
        Map<String,JsonNode> evidence=new HashMap<>(),documents=new HashMap<>();
        for(var e:request.path("evidence")) require(evidence.put(e.path("evidenceId").asString(),e)==null);
        for(var doc:request.path("documents")) documents.put(doc.path("noteId").asString(),doc);
        // 연결형 카드 선별의 쌍(a·b에 키워드와 글만 있다)은 근거 id를 싣지 않는다.
        for(var pair:request.path("pairs")) if(!(pair.has("a") && pair.has("b"))) for(String side:new String[]{"left","right"}) {
            JsonNode occurrence=pair.path(side),span=evidence.get(occurrence.path("evidenceId").asString());require(span!=null);
            JsonNode document=documents.get(span.path("noteId").asString());require(document!=null);
            require(occurrence.path("topicId").equals(document.path("topic").path("id")) && span.path("quote").asString().contains(occurrence.path("surface").asString()));
        }
        if(!evidence.isEmpty()) walkEvidenceReferences(request,evidence.keySet());
    }
    private static void claims(JsonNode explanation,Set<String> evidence) {
        ids(explanation.path("claims"),"claimRef");
        for(var claim:explanation.path("claims")) {
            require("assumption".equals(claim.path("kind").asString()) || !claim.path("evidenceIds").isEmpty());
            subset(evidence,claim.path("evidenceIds"));
        }
    }
    private static void walkEvidenceReferences(JsonNode node,Set<String> evidence) {
        if(node.isObject()) {
            if(node.has("evidenceIds")) subset(evidence,node.path("evidenceIds"));
            for(var field:node.properties()) walkEvidenceReferences(field.getValue(),evidence);
        } else if(node.isArray()) for(var child:node) walkEvidenceReferences(child,evidence);
    }
    private static void derivations(JsonNode request,JsonNode response) {
        Set<String> notes=ids(request.path("documents"),"noteId");
        Set<String> facts=ids(request.path("facts"),"factId");
        require(notes.equals(strings(response.path("noveltyScope").path("noteIds"))));
        Map<String,String> factNotes=new HashMap<>();
        for(var fact:request.path("facts")) factNotes.put(fact.path("factId").asString(),fact.path("evidence").path("noteId").asString());
        Map<String,JsonNode> derivations=new HashMap<>();
        for(var derivation:response.path("derivations")) {
            require(derivations.put(derivation.path("derivationId").asString(),derivation)==null);
            subset(notes,derivation.path("noteIds")); subset(facts,derivation.path("premiseFactIds"));
            Set<String> contributing=new HashSet<>();
            for(var fact:derivation.path("premiseFactIds")) contributing.add(factNotes.get(fact.asString()));
            require(contributing.equals(strings(derivation.path("noteIds"))));
            subset(facts,derivation.path("duplicateOfFactIds"));
            subset(facts,derivation.path("soundness").path("unfaithfulFactIds"));
            for(var condition:derivation.path("conditions")) if(!condition.path("factId").isNull()) member(facts,condition.path("factId"));
            for(var step:derivation.path("steps")) subset(facts,step.path("factIds"));
        }
        for(var derivation:derivations.values()) {
            var dependency=derivation.path("dependsOn");
            if("R1".equals(derivation.path("rule").asString())) require(dependency.isNull());
            else require(!dependency.isNull());
            if(!dependency.isNull()) {
                JsonNode parent=derivations.get(dependency.asString());
                require(parent!=null && "R2".equals(derivation.path("rule").asString())
                        && "R1".equals(parent.path("rule").asString()) && parent.path("dependsOn").isNull());
                for(String key:new String[]{"algorithm","structure"}) require(parent.path(key).path("key").equals(derivation.path(key).path("key")));
                require(parent.path("role").equals(derivation.path("role")));
                require(strings(derivation.path("premiseFactIds")).containsAll(strings(parent.path("premiseFactIds"))));
            }
        }
        require(facts.containsAll(ids(response.path("unusedFacts"),"factId")));
    }
    private static void links(JsonNode request,JsonNode response) {
        Set<String> candidates=ids(request.path("candidates"),"noteId");
        Set<String> actual=ids(response.path("links"),"noteId"); require(candidates.containsAll(actual));
        require(actual.size()<=request.path("k").asInt(10));
        String source=request.path("note").path("noteId").asString();
        Set<String> types=ids(request.path("policy").path("relationTypes"),"code");
        for(var link:response.path("links")) {
            String target=link.path("noteId").asString(); require(!source.equals(target));
            for(var bridge:link.path("bridges")) {
                if(!bridge.path("evidence").isNull()) require(source.equals(bridge.path("evidence").path("noteId").asString()));
                if(!bridge.path("candidateEvidence").isNull()) require(target.equals(bridge.path("candidateEvidence").path("noteId").asString()));
            }
            for(var path:link.path("paths")) {
                Set<String> contributing=new HashSet<>(); Set<Integer> orders=new HashSet<>();
                for(var step:path.path("steps")) {
                    String note=step.path("noteId").asString(); require(Set.of(source,target).contains(note));
                    contributing.add(note); require(orders.add(step.path("stepOrder").asInt())); member(types,step.path("typeCode"));
                    for(var span:step.path("evidence")) require(note.equals(span.path("noteId").asString()));
                    for(var span:step.path("context")) require(note.equals(span.path("noteId").asString()));
                }
                require(contributing.size()==2 && orders.equals(Set.of(1,2)));
                if(!path.path("proposedTypeCode").isNull()) member(types,path.path("proposedTypeCode"));
                String first=null,second=null,expected=null;
                for(var step:path.path("steps")) if(step.path("stepOrder").asInt()==1) first=step.path("typeCode").asString();else second=step.path("typeCode").asString();
                for(var rule:request.path("policy").path("compositionRules")) if(rule.path("firstType").asString().equals(first) && rule.path("secondType").asString().equals(second)) expected=rule.path("resultType").asString();
                require(expected==null?path.path("proposedTypeCode").isNull():expected.equals(path.path("proposedTypeCode").asString()));
            }
        }
    }
    /** found면 1~maxSources개, none이면 없음. URL은 중복이 없고 안전하며, yes가 partly보다 앞선다. */
    private static void external(JsonNode request,JsonNode response) {
        JsonNode items=response.path("externalKnowledge");
        require("found".equals(response.path("status").asString())==!items.isEmpty());
        require(items.size()<=request.path("maxSources").asInt(1));
        Set<String> urls=new HashSet<>();boolean partly=false;
        for(var item:items) {
            String url=item.path("sourceUrl").asString();require(safeUrl(url) && urls.add(url));
            boolean yes="yes".equals(item.path("support").asString());require(!(yes && partly));partly|=!yes;
        }
    }
    /** http·https, 사용자 정보 없음, localhost·내부 이름·사설·링크 로컬 주소가 아닌 URL만 카드에 보인다. */
    static boolean safeUrl(String value) {
        try {
            var uri=new java.net.URI(value);String host=uri.getHost();
            if(!Set.of("http","https").contains(uri.getScheme()) || host==null || uri.getRawUserInfo()!=null) return false;
            host=host.toLowerCase(java.util.Locale.ROOT).replaceAll("\\.$","");
            if(host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal") || !host.contains(".") && !host.startsWith("[")) return false;
            if(host.matches("[0-9.]+") && !host.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return false;
            // 숫자 주소만 해석한다. 이름은 DNS를 조회하지 않는다.
            if(host.matches("[0-9.]+") || host.startsWith("[")) {
                var address=java.net.InetAddress.getByName(host);
                return !(address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress()
                        || address.isMulticastAddress() || address instanceof java.net.Inet6Address v6 && (v6.getAddress()[0]&0xfe)==0xfc);
            }
            return true;
        } catch(java.net.URISyntaxException | java.net.UnknownHostException invalid) { return false; }
    }
    static Set<String> ids(JsonNode array,String key) {
        Set<String> result=new HashSet<>(); for(var item:array) require(result.add(item.path(key).asString())); return result;
    }
    private static Set<String> strings(JsonNode array) {
        Set<String> result=new HashSet<>(); for(var item:array) require(result.add(item.asString())); return result;
    }
    private static void member(Set<String> permitted,JsonNode ref) { require(permitted.contains(ref.asString())); }
    private static void subset(Set<String> permitted,JsonNode refs) { require(permitted.containsAll(strings(refs))); }
}
