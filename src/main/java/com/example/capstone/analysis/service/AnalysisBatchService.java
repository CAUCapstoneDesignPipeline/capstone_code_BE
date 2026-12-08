package com.example.capstone.analysis.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.dto.response.AnalysisBatchResponse;
import com.example.capstone.analysis.repository.AnalysisProgressRepository;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.global.request.LimitedBody;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.note.repository.NoteRepository;

/**
 * 일괄 분석 접수 POST /analysis/batch (docs #63). 폴더를 동기화한 뒤와 예시 노트를 넣은 뒤에 앱이 보내는 사용자의 명시 요청이다.
 * 확인 순서는 인증 → 플래그(connections_home·folder_link가 모두 꺼져 있으면 본문이 틀려도 404) → 입력 검증 → 노트 소유(하나라도 없거나 남의 노트면 404,
 * 아무것도 접수하지 않음) → AI 사용 가능 여부(503, 단건 요청과 같은 응답)다.
 */
@Service
public class AnalysisBatchService {
    public static final int MAX_NOTES=500;
    private final AnalysisWorkService work;
    private final AiActivationService activation;
    private final AnalysisProgressRepository progress;
    private final FeatureFlagService features;
    private final NoteRepository notes;
    private final ObjectMapper mapper;
    public AnalysisBatchService(AnalysisWorkService work,AiActivationService activation,AnalysisProgressRepository progress,FeatureFlagService features,
            NoteRepository notes,ObjectMapper mapper) {
        this.work=work;this.activation=activation;this.progress=progress;this.features=features;this.notes=notes;this.mapper=mapper;
    }

    /** 본문을 읽기 전의 플래그 확인. 두 플래그가 모두 꺼진 계정은 본문을 읽지 않고 404다. */
    public void checkEnabled(UUID user) {
        if(!features.connectionsHomeEnabled(user) && !features.folderLinkEnabled(user)) throw new ApiException(ErrorCode.NOT_FOUND,"사용할 수 없는 기능입니다.");
    }

    /** 트랜잭션은 AnalysisWorkService가 연다(단건 요청과 같이 AI 꺼짐 확인을 트랜잭션 밖에서 마무리한다). 본문은 한도까지만 읽은 것이다. */
    public AnalysisBatchResponse request(UUID user,LimitedBody body) {
        checkEnabled(user);
        if(body.tooLarge()) throw TextValidation.invalid("body","too_large","요청이 너무 큽니다.");
        List<UUID> ids=noteIds(body.bytes());
        if(ids!=null && notes.countByUserIdAndIdIn(user,ids)!=ids.size()) throw new ApiException(ErrorCode.NOT_FOUND,"삭제된 노트입니다");
        activation.requireAvailable();
        int accepted;
        try { accepted=work.submitBatch(user,ids,activation.policyFingerprint()); }
        catch(ApiException failure) {
            // afterCompletion 콜백 오류를 Spring이 삼켜도 정상 off 응답 전에 동기 확인한다(단건 요청과 같다).
            if(failure.errorCode()==ErrorCode.AI_UNAVAILABLE) activation.flushRevocation();
            throw failure;
        }
        return new AnalysisBatchResponse(accepted,progress.progress(user));
    }

    /** {"noteIds":[...]}: 정규 UUID 1~500개, 중복 없음. 본문이 없거나 {}면 null(분석되지 않은 내 노트 전부). */
    private List<UUID> noteIds(byte[] body) {
        if(body==null || body.length==0) return null;
        JsonNode root;
        try { root=mapper.readTree(body); }
        catch(JacksonException malformed) { throw TextValidation.invalid("body","invalid","요청 형식이 올바르지 않습니다."); }
        if(root==null || root.isMissingNode()) return null;
        if(!root.isObject()) throw TextValidation.invalid("body","invalid","요청 형식이 올바르지 않습니다.");
        for(String field:root.propertyNames()) {
            if(!"noteIds".equals(field)) throw TextValidation.invalid(field,"unknown","알 수 없는 필드가 있습니다.");
        }
        JsonNode ids=root.get("noteIds");
        if(ids==null) return null;
        if(!ids.isArray() || ids.isEmpty() || ids.size()>MAX_NOTES) throw invalid("invalid");
        var out=new ArrayList<UUID>(ids.size());
        Set<UUID> seen=new HashSet<>();
        for(JsonNode id:ids) {
            if(!id.isString()) throw invalid("invalid");
            UUID parsed;
            try { parsed=UUID.fromString(id.asString()); } catch(IllegalArgumentException bad) { throw invalid("invalid"); }
            if(!parsed.toString().equalsIgnoreCase(id.asString())) throw invalid("invalid");
            if(!seen.add(parsed)) throw invalid("duplicate");
            out.add(parsed);
        }
        return out;
    }
    private static ApiException invalid(String reason) {
        return TextValidation.invalid("noteIds",reason,"노트 id 목록(1~"+MAX_NOTES+"개, 중복 없이)을 다시 보내세요.");
    }
}
