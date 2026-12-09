package com.example.capstone.analysis.client;

public enum AiOperation {
    EXTRACT("extract", "ExtractRequest", "ExtractResponse"),
    EMBEDDINGS("embeddings", "EmbeddingsRequest", "EmbeddingsResponse"),
    MERGE("merge-decisions", "MergeRequest", "MergeResponse"),
    BRIDGES("verifications/bridges", "VerifyBridgesRequest", "VerifyBridgesResponse"),
    EDGES("verifications/edges", "VerifyEdgesRequest", "VerifyEdgesResponse"),
    EXPLAIN("explanations", "ExplainRequest", "ExplainResponse"),
    VERIFY_EXPLANATION("verifications/explanations", "VerifyExplanationRequest", "VerifyExplanationResponse"),
    LINKS("note-links", "LinksRequest", "LinksResponse"),
    FACTS("facts", "FactsRequest", "FactsResponse"),
    DERIVE("derivations", "DeriveRequest", "DeriveResponse"),
    EXTERNAL_KNOWLEDGE("external-knowledge", "ExternalKnowledgeRequest", "ExternalKnowledgeResponse"),
    // 비슷한 개념 추천(docs #55). 스키마 사본은 ai/analogy-schemas.json이고 분석에 필요한 profile 목록에는 넣지 않는다.
    ANALOGY_PARAGRAPHS("analogy/paragraphs", "AnalogySegmentRequest", "AnalogySegmentResponse"),
    ANALOGY_HYPOTHESES("analogy/hypotheses", "AnalogyHypothesesRequest", "AnalogyHypothesesResponse"),
    ANALOGY_RANKINGS("analogy/rankings", "AnalogyRankingsRequest", "AnalogyRankingsResponse"),
    ANALOGY_MAPPINGS("analogy/mappings", "AnalogyMappingRequest", "AnalogyMappingResponse"),
    ANALOGY_VERIFICATIONS("verifications/analogies", "AnalogyVerifyRequest", "AnalogyVerifyResponse"),
    // 연결형 카드(docs #92). 스키마 사본은 ai/link-schemas.json이고 분석에 필요한 profile 목록에는 넣지 않는다.
    LINK_SENTENCES("link-cards/sentences", "LinkSentencesRequest", "LinkSentencesResponse"),
    LINK_SCREENINGS("link-cards/pair-screenings", "LinkScreenRequest", "LinkScreenResponse"),
    LINK_CARDS("link-cards/cards", "LinkCardRequest", "LinkCardResponse");

    private final String path;
    private final String requestSchema;
    private final String responseSchema;
    AiOperation(String path, String requestSchema, String responseSchema) {
        this.path = path; this.requestSchema = requestSchema; this.responseSchema = responseSchema;
    }
    public String path() { return path; }
    public String requestSchema() { return requestSchema; }
    public String responseSchema() { return responseSchema; }
}
