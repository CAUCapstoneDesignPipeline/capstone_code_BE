package com.example.capstone.link.service;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.global.request.LimitedBody;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.link.config.NoteLinkProperties;
import com.example.capstone.link.domain.NoteLink;
import com.example.capstone.link.dto.response.NoteLinkListResponse;
import com.example.capstone.link.dto.response.NoteLinkResponse;
import com.example.capstone.link.dto.response.NoteLinkSyncResponse;
import com.example.capstone.link.repository.LinkedNoteRepository;
import com.example.capstone.link.repository.NoteLinkRepository;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 폴더 연결과 동기화의 시작·끝내기(#216, docs #63). 만드는 요청(연결 만들기, 동기화 세 단계)은 folder_link가 이 계정에 켜져 있어야 하고
 * 꺼져 있으면 본문이 틀려도 없는 경로처럼 404다. 연결 목록은 플래그를 보지 않는다.
 * 확인 순서는 인증 → 플래그 → 연결 소유 → 동기화 id → 입력 검증이고, 다른 사용자의 연결은 없는 연결과 같은 404다.
 */
@Service
@EnableConfigurationProperties(NoteLinkProperties.class)
public class NoteLinkService {
    private final NoteLinkRepository links;
    private final LinkedNoteRepository linkedNotes;
    private final AppUserRepository users;
    private final FeatureFlagService features;
    private final NoteLinkProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;

    public NoteLinkService(NoteLinkRepository links, LinkedNoteRepository linkedNotes, AppUserRepository users, FeatureFlagService features,
            NoteLinkProperties properties, ObjectMapper mapper, Clock clock) {
        this.links = links; this.linkedNotes = linkedNotes; this.users = users; this.features = features;
        this.properties = properties; this.mapper = mapper; this.clock = clock;
    }

    /** 이 사용자의 연결을 만든 순서로 준다. 플래그와 무관하다(연결 끊기에 필요해 끈 뒤에도 준다). */
    @Transactional(readOnly = true)
    public NoteLinkListResponse list(UUID userId) {
        Map<UUID, long[]> counts = new HashMap<>();
        for (Object[] row : linkedNotes.counts(userId)) {
            counts.put((UUID) row[0], new long[] {((Number) row[1]).longValue(), ((Number) row[2]).longValue()});
        }
        return new NoteLinkListResponse(links.findByUserIdOrderByCreatedAtAscIdAsc(userId).stream()
                .map(link -> response(link, counts.getOrDefault(link.getId(), new long[2]))).toList());
    }

    /** 연결 하나를 만든다. 노트는 아직 들어오지 않는다. 계정당 10개를 넘으면 409 NOTE_LINK_LIMIT_EXCEEDED다. */
    @Transactional
    public NoteLinkResponse create(UUID userId, LimitedBody body) {
        features.requireFor(FeatureFlag.FOLDER_LINK, userId);
        if (body.tooLarge()) throw TextValidation.invalid("body", "too_large", "요청이 너무 큽니다.");
        String name = createName(body.bytes());
        lock(userId);
        if (links.countByUserId(userId) >= NoteLinkProperties.MAX_LINKS) {
            throw new ApiException(ErrorCode.NOTE_LINK_LIMIT_EXCEEDED, "연결은 " + NoteLinkProperties.MAX_LINKS + "개까지 만들 수 있습니다.");
        }
        NoteLink link = links.saveAndFlush(new NoteLink(userId, name, now()));
        return response(link, new long[2]);
    }

    /** 동기화 한 번을 시작한다. 진행 중이던 것이 있으면 새것으로 바뀌고 앞의 syncId는 409가 된다. */
    @Transactional
    public NoteLinkSyncResponse start(UUID userId, String rawLinkId) {
        features.requireFor(FeatureFlag.FOLDER_LINK, userId);
        lock(userId);
        NoteLink link = owned(userId, rawLinkId);
        Instant now = now();
        link.startSync(UUID.randomUUID(), now);
        links.saveAndFlush(link);
        return new NoteLinkSyncResponse(link.getSyncId(), link.getId(), now, limits());
    }

    /**
     * 동기화를 끝낸다. 이 연결의 노트 가운데 이번 동기화에서 경로가 한 번도 오지 않은 노트에 사라짐 표시를 붙이고(노트와 분석 결과는 지우지 않는다)
     * lastSyncedAt을 지금으로 바꾼다. 끝낸 동기화를 다시 끝내면 409다.
     */
    @Transactional
    public NoteLinkResponse finish(UUID userId, String rawLinkId, String rawSyncId) {
        features.requireFor(FeatureFlag.FOLDER_LINK, userId);
        lock(userId);
        NoteLink link = syncing(userId, rawLinkId, rawSyncId);
        linkedNotes.markMissing(userId, link.getId(), link.getSyncSeq());
        link = owned(userId, link.getId().toString());
        link.finishSync(now());
        links.saveAndFlush(link);
        return response(link, counts(userId, link.getId()));
    }

    /** 소유한 연결이고 rawSyncId가 그 연결의 진행 중인 동기화일 때 그 연결. 호출자가 플래그를 보고 사용자 행을 잠근 뒤 부른다. */
    NoteLink syncing(UUID userId, String rawLinkId, String rawSyncId) {
        NoteLink link = owned(userId, rawLinkId);
        UUID sync = uuid(rawSyncId);
        if (sync == null || !link.syncing(sync)) {
            throw new ApiException(ErrorCode.NOTE_LINK_SYNC_CONFLICT, "다른 곳에서 다시 연결을 시작했습니다. 처음부터 다시 시도하세요.");
        }
        return link;
    }

    NoteLinkSyncResponse.Limits limits() {
        return new NoteLinkSyncResponse.Limits(properties.filesPerRequest(), properties.requestBytes(), properties.notes(),
                NoteLinkProperties.MAX_BODY_CHARS, NoteLinkProperties.MAX_ANALYZABLE_CHARS,
                properties.folderDepth(), properties.newTopicsPerRequest(), properties.topics());
    }

    /**
     * 본문을 읽기 전의 확인(플래그 → 연결 소유 → 동기화 id). 잠그지 않으므로 본문을 받는 동안 사용자 행 잠금과 DB 연결을 잡지 않는다.
     * 본문을 읽은 뒤 {@link NoteLinkSyncService#send}가 잠근 상태에서 같은 확인을 다시 한다.
     */
    @Transactional(readOnly = true)
    public void checkSyncing(UUID userId, String rawLinkId, String rawSyncId) {
        features.requireFor(FeatureFlag.FOLDER_LINK, userId);
        syncing(userId, rawLinkId, rawSyncId);
    }

    /** 연결 만들기의 본문을 읽기 전의 플래그 확인. 꺼진 계정은 본문을 읽지 않고 404다. */
    public void checkEnabled(UUID userId) {
        features.requireFor(FeatureFlag.FOLDER_LINK, userId);
    }

    private NoteLink owned(UUID userId, String rawLinkId) {
        UUID id = uuid(rawLinkId);
        if (id == null) throw linkNotFound();
        return links.findByIdAndUserId(id, userId).orElseThrow(NoteLinkService::linkNotFound);
    }

    private long[] counts(UUID userId, UUID linkId) {
        for (Object[] row : linkedNotes.counts(userId)) {
            if (linkId.equals(row[0])) return new long[] {((Number) row[1]).longValue(), ((Number) row[2]).longValue()};
        }
        return new long[2];
    }

    private String createName(byte[] body) {
        JsonNode root;
        try {
            root = body == null || body.length == 0 ? null : mapper.readTree(body);
        } catch (JacksonException malformed) {
            throw TextValidation.invalid("body", "invalid", "요청 형식이 올바르지 않습니다.");
        }
        if (root == null || !root.isObject()) throw TextValidation.invalid("body", "invalid", "요청 형식이 올바르지 않습니다.");
        for (String field : root.propertyNames()) {
            if (!"kind".equals(field) && !"name".equals(field)) throw TextValidation.invalid(field, "unknown", "알 수 없는 필드가 있습니다.");
        }
        JsonNode kind = root.get("kind");
        if (kind == null || !kind.isString() || !NoteLink.KIND_FOLDER.equals(kind.asString())) {
            throw TextValidation.invalid("kind", "invalid", "연결 종류는 folder만 쓸 수 있습니다.");
        }
        JsonNode rawName = root.get("name");
        if (rawName == null || !rawName.isString()) throw TextValidation.invalid("name", "empty", "연결 이름을 입력하세요.");
        String name = Normalizer.normalize(rawName.asString().trim(), Normalizer.Form.NFC);
        if (name.isEmpty()) throw TextValidation.invalid("name", "empty", "연결 이름을 입력하세요.");
        if (name.codePointCount(0, name.length()) > 100) throw TextValidation.invalid("name", "too_long", "연결 이름은 100자 이하로 입력하세요.");
        return name;
    }

    private static NoteLinkResponse response(NoteLink link, long[] counts) {
        return new NoteLinkResponse(link.getId(), link.getKind(), link.getName(), (int) counts[0], (int) counts[1], link.getCreatedAt(), link.getLastSyncedAt());
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }

    private void lock(UUID userId) {
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다."));
    }

    static UUID uuid(String value) {
        if (value == null) return null;
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equalsIgnoreCase(value) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static ApiException linkNotFound() { return new ApiException(ErrorCode.NOT_FOUND, "연결을 찾을 수 없습니다."); }
}
