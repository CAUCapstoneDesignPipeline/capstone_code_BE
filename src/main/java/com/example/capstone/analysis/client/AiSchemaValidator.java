package com.example.capstone.analysis.client;

import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Closed, bounded schemas exported from AI develop 4df46989ce87bf1053f3e1f42ffd4bfe1c06786f (pydantic model_json_schema of app/schemas), 404dabf 기준에서
 * Derivation.fingerprint·basisHash, FactsResponse.factsHash, Fact.contentHash가 늘었다. 새 필드는 required에서 빼서
 * 404dabf 응답(필드 없음)도 계속 받는다.
 * LinksRequest·LinksResponse는 AI #33 1단계(accepted)를 내보낸 값이다. 응답의 accepted는 기본값이 있어 그 전의 AI 응답도 받는다.
 * 비슷한 개념 추천(docs #55)의 요청·응답은 계약 ai-openapi.yaml의 AiAnalogy* 스키마에서 Ai를 뺀 이름으로 옮긴 별도 파일
 * /ai/analogy-schemas.json에 둔다. AI 자동 배포는 schemas.json의 이름만 대조하므로 그 파일은 배포 검사에 들어가지 않는다.
 * 필기 변환(docs #73)의 쪽 변환 요청·응답도 같은 방식으로 AiConversion*에서 Ai를 뺀 이름으로 /ai/conversion-schemas.json에 둔다(AI 573bf64의 app/schemas/conversion.py).
 * 알림의 다른 뜻 판정(docs #77)의 요청·응답도 같은 방식으로 AiReminderSense*에서 Ai를 뺀 이름으로 /ai/reminder-schemas.json에 둔다(AI 5f46833의 app/schemas/reminder.py).
 * 연결형 카드(docs #92)의 세 operation도 같은 방식으로 계약의 AiLink*에서 Ai를 뺀 이름으로 /ai/link-schemas.json에 둔다(docs 00964fc의 ai-openapi.yaml).
 * Implements only the keywords in that pinned schema set; no remote reference resolution. */
@Component
public final class AiSchemaValidator {
    private final JsonNode schemas;
    public AiSchemaValidator(ObjectMapper mapper) {
        try (var in = getClass().getResourceAsStream("/ai/schemas.json");var extra = getClass().getResourceAsStream("/ai/analogy-schemas.json");
             var conversion = getClass().getResourceAsStream("/ai/conversion-schemas.json");var reminder = getClass().getResourceAsStream("/ai/reminder-schemas.json");
             var link = getClass().getResourceAsStream("/ai/link-schemas.json")) {
            var merged = (tools.jackson.databind.node.ObjectNode) mapper.readTree(in);
            for (var entry : mapper.readTree(extra).properties()) if (merged.putIfAbsent(entry.getKey(), entry.getValue()) != null) throw new IllegalStateException();
            for (var entry : mapper.readTree(conversion).properties()) if (merged.putIfAbsent(entry.getKey(), entry.getValue()) != null) throw new IllegalStateException();
            for (var entry : mapper.readTree(reminder).properties()) if (merged.putIfAbsent(entry.getKey(), entry.getValue()) != null) throw new IllegalStateException();
            for (var entry : mapper.readTree(link).properties()) if (merged.putIfAbsent(entry.getKey(), entry.getValue()) != null) throw new IllegalStateException();
            schemas = merged;
        } catch (Exception exception) { throw new IllegalStateException("Pinned AI schemas unavailable"); }
    }
    public void validate(String name, JsonNode value) {
        JsonNode schema = schemas.path(name);
        if (schema.isMissingNode() || !matches(schema, value, schema, 0)) {
            throw new AiCallException(AiCallException.Reason.INVALID_RESPONSE);
        }
    }
    private boolean matches(JsonNode schema, JsonNode value, JsonNode root, int depth) {
        if (depth > 80 || value == null || value.isMissingNode()) return false;
        if (schema.has("$ref")) {
            String ref = schema.path("$ref").asString();
            return ref.startsWith("#/$defs/") && matches(root.at(ref.substring(1)), value, root, depth + 1);
        }
        if (schema.has("anyOf")) {
            boolean found = false;
            for (var branch : schema.path("anyOf")) found |= matches(branch, value, root, depth + 1);
            if (!found) return false;
        }
        if (schema.has("const") && !schema.get("const").equals(value)) return false;
        if (schema.has("enum")) {
            boolean found = false;
            for (var choice : schema.get("enum")) found |= choice.equals(value);
            if (!found) return false;
        }
        String type = schema.path("type").asString("");
        if (!type.isEmpty() && !switch (type) {
            case "object" -> value.isObject(); case "array" -> value.isArray();
            case "string" -> value.isString(); case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber() && Double.isFinite(value.asDouble());
            case "boolean" -> value.isBoolean(); case "null" -> value.isNull(); default -> false;
        }) return false;
        if (value.isObject()) {
            for (var required : schema.path("required")) if (!value.has(required.asString())) return false;
            for (var entry : value.properties()) {
                JsonNode property = schema.path("properties").path(entry.getKey());
                if (!property.isMissingNode()) {
                    if (!matches(property, entry.getValue(), root, depth + 1)) return false;
                } else if (schema.has("additionalProperties")) {
                    var additional = schema.get("additionalProperties");
                    if (additional.isBoolean() && !additional.asBoolean()) return false;
                    if (additional.isObject() && !matches(additional, entry.getValue(), root, depth + 1)) return false;
                }
            }
        }
        if (value.isArray()) {
            if (value.size() < schema.path("minItems").asInt(0)
                    || value.size() > schema.path("maxItems").asInt(10000)) return false;
            if (schema.has("items")) for (var item : value) if (!matches(schema.get("items"), item, root, depth + 1)) return false;
        }
        if (value.isString()) {
            String text = value.asString(); int length = text.codePointCount(0, text.length());
            if (length < schema.path("minLength").asInt(0) || length > schema.path("maxLength").asInt(4_194_304)) return false;
            if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").asString()).matcher(text).find()) return false;
        }
        if (value.isNumber()) {
            double n = value.asDouble();
            if (!Double.isFinite(n) || (schema.has("minimum") && n < schema.get("minimum").asDouble())
                    || (schema.has("maximum") && n > schema.get("maximum").asDouble())) return false;
        }
        return true;
    }
}
