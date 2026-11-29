package com.example.capstone.analysis.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.config.AcceptedKnowledgeProperties;
import com.example.capstone.analysis.repository.AcceptedKnowledgeRepository;

/** AI note-links 요청에 실을 받아들인 지식을 고른다. AI 계약(LinksRequest.accepted)의 한도를 넘는 항목은 보내지 않는다. */
@Service
public class AcceptedKnowledgeService {
    static final int LIMIT=200,MAX_SOURCES=20,MAX_LABELS=8,MAX_CONCLUSION=2000,MAX_LABEL=200;
    private final AcceptedKnowledgeProperties properties;
    private final AcceptedKnowledgeRepository repository;
    public AcceptedKnowledgeService(AcceptedKnowledgeProperties properties,AcceptedKnowledgeRepository repository) {
        this.properties=properties;this.repository=repository;
    }

    /** 꺼져 있으면 빈 목록이다. notes는 이번 분석에 실린 노트다. */
    @Transactional(readOnly=true)
    public List<JsonNode> forNotes(UUID user,List<UUID> notes) {
        if(!properties.enabled()) return List.of();
        var usable=new ArrayList<JsonNode>();
        for(JsonNode item:repository.forNotes(user,notes,LIMIT)) if(sendable(item)) usable.add(item);
        return usable;
    }

    /**
     * 근거 구간을 지금 노트 본문의 위치로 맞춘다. 같은 문장이 자리를 옮겼으면 저장된 위치에 가장 가까운 곳으로 고치고,
     * 문장이 하나라도 사라진 지식은 뺀다(근거 소실). 문장이 다시 생기면 다음 분석에서 되살아난다.
     * bodies는 이번 분석에 실린 노트의 noteId → 본문이다.
     */
    public static List<JsonNode> locate(List<JsonNode> items,Map<String,String> bodies) {
        var located=new ArrayList<JsonNode>();
        for(JsonNode item:items) {
            ObjectNode copy=(ObjectNode)item.deepCopy();boolean live=true;
            for(JsonNode source:copy.path("sources")) {
                String body=bodies.get(source.path("noteId").asString()),quote=source.path("quote").asString();int stored=source.path("startOffset").asInt();
                if(body==null) { live=false;break; }
                int best=-1;for(int at=body.indexOf(quote);at>=0;at=body.indexOf(quote,at+1)) if(best<0 || Math.abs(at-stored)<Math.abs(best-stored)) best=at;
                if(best<0) { live=false;break; }
                ((ObjectNode)source).put("startOffset",best).put("endOffset",best+quote.length());
            }
            if(live) located.add(copy);
        }
        return located;
    }

    private static boolean sendable(JsonNode item) {
        int sources=item.path("sources").size(),labels=item.path("labels").size();String conclusion=item.path("conclusion").asString();
        if(sources<1 || sources>MAX_SOURCES || labels<1 || labels>MAX_LABELS || conclusion.isBlank() || conclusion.length()>MAX_CONCLUSION) return false;
        for(JsonNode label:item.path("labels")) if(label.asString().isBlank() || label.asString().length()>MAX_LABEL) return false;
        for(JsonNode source:item.path("sources")) if(source.path("quote").asString().isEmpty() || source.path("endOffset").asInt()<1) return false;
        return item.path("external").size()<=1;
    }
}
