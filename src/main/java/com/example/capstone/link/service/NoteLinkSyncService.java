package com.example.capstone.link.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.analysis.service.AnalogyIndexService;
import com.example.capstone.analysis.service.AnalysisInvalidationService;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.global.validation.TextValidation;
import com.example.capstone.link.config.NoteLinkProperties;
import com.example.capstone.link.domain.NoteLink;
import com.example.capstone.link.dto.response.NoteLinkSyncFileResultsResponse;
import com.example.capstone.link.dto.response.NoteLinkSyncFileResultsResponse.Result;
import com.example.capstone.link.repository.LinkedNoteRepository;
import com.example.capstone.link.service.SyncFiles.SyncFile;
import com.example.capstone.note.domain.Note;
import com.example.capstone.note.repository.NoteRepository;
import com.example.capstone.topic.service.TopicService;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 동기화 파일 보내기(#216). 브라우저가 읽은 파일 목록과 바뀐 파일의 본문을 받아 새 파일·바뀐 파일만 노트로 반영한다.
 * <ul>
 *   <li>(연결, 경로)로 노트를 찾는다. 없으면 만들고(created), 보낸 sha256이 저장된 값과 다를 때만 본문을 바꾼다(updated, version +1).
 *       같으면 그대로 둔다(unchanged). 바뀌었는지는 해시로만 가리며 수정 시각은 저장만 한다.</li>
 *   <li>요청 하나는 한 트랜잭션이다. 형식 오류(400)와 한도 초과(413)는 그 요청의 파일을 하나도 반영하지 않는다.</li>
 *   <li>연결한 폴더 바로 아래의 하위 폴더는 최상위 주제, 더 깊은 폴더는 하위 주제, 바로 아래 파일은 미분류다. 이미 들어온 노트는 주제를 옮기지 않는다.</li>
 *   <li>제목은 확장자를 뺀 파일 이름이며 만들 때 한 번 정한다. 같은 주제에 같은 제목이 있으면 " (1)"부터 빈 번호를 붙이고(99까지), 없으면 넘긴다.</li>
 *   <li>분석 작업은 만들지 않는다. 앱이 동기화를 끝낸 뒤 일괄 접수를 보낸다.</li>
 * </ul>
 */
@Service
public class NoteLinkSyncService {
    private static final int MAX_TITLE_NUMBER = 99;
    private final NoteLinkService links;
    private final LinkedNoteRepository linkedNotes;
    private final NoteRepository notes;
    private final TopicService topics;
    private final AppUserRepository users;
    private final FeatureFlagService features;
    private final AnalysisInvalidationService invalidation;
    private final AnalogyIndexService analogyIndex;
    private final NoteLinkProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;

    public NoteLinkSyncService(NoteLinkService links, LinkedNoteRepository linkedNotes, NoteRepository notes, TopicService topics,
            AppUserRepository users, FeatureFlagService features, AnalysisInvalidationService invalidation, AnalogyIndexService analogyIndex,
            NoteLinkProperties properties, ObjectMapper mapper, Clock clock) {
        this.links = links; this.linkedNotes = linkedNotes; this.notes = notes; this.topics = topics; this.users = users;
        this.features = features; this.invalidation = invalidation; this.analogyIndex = analogyIndex;
        this.properties = properties; this.mapper = mapper; this.clock = clock;
    }

    /**
     * 파일 묶음 하나를 반영한다. tooLarge는 요청 본문이 maxRequestBytes를 넘었다는 뜻이고(컨트롤러가 그 이상 읽지 않는다)
     * 연결 소유와 동기화 id를 확인한 뒤 413이다. 결과는 요청의 files와 같은 순서, 같은 개수다.
     */
    @Transactional
    public NoteLinkSyncFileResultsResponse send(UUID userId, String rawLinkId, String rawSyncId, byte[] body, boolean tooLarge) {
        features.requireFor(FeatureFlag.FOLDER_LINK, userId);
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다."));
        NoteLink link = links.syncing(userId, rawLinkId, rawSyncId);
        if (tooLarge) throw SyncFiles.tooMuch();
        List<SyncFile> files = SyncFiles.parse(read(body), properties.filesPerRequest());

        Map<String, LinkedNoteRepository.LinkedFile> existing = new HashMap<>();
        for (var file : linkedNotes.files(userId, link.getId(), files.stream().map(SyncFile::path).toList())) {
            existing.put(file.getExternalPath(), file);
        }
        long noteCount = linkedNotes.countLinked(userId, link.getId());
        int seq = link.getSyncSeq();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Map<String, UUID> topicCache = new HashMap<>();
        List<Result> results = new ArrayList<>(files.size());
        boolean changed = false;
        for (SyncFile file : files) {
            var known = existing.get(file.path());
            UUID noteId = known == null ? null : known.getId();
            String skip = SyncFiles.skipReason(file);
            if (skip != null) {
                if (noteId != null) linkedNotes.seen(userId, noteId, seq);
                results.add(Result.skipped(file.path(), skip, noteId));
                continue;
            }
            if (noteId != null && known.getExternalSha256().equals(file.sha256())) {
                linkedNotes.unchanged(userId, noteId, seq, file.modifiedAt());
                results.add(Result.of(file.path(), NoteLinkSyncFileResultsResponse.UNCHANGED, noteId));
                continue;
            }
            if (file.body() == null) {
                if (noteId != null) linkedNotes.seen(userId, noteId, seq);
                results.add(Result.of(file.path(), NoteLinkSyncFileResultsResponse.NEEDS_BODY, null));
                continue;
            }
            // 글로 저장할 수 없는 본문은 그 파일만 넘긴다. 같은 요청의 다른 파일은 그대로 반영한다.
            if (!SyncFiles.storable(file.body())) {
                if (noteId != null) linkedNotes.seen(userId, noteId, seq);
                results.add(Result.skipped(file.path(), "unsupported_type", noteId));
                continue;
            }
            int chars = SyncFiles.chars(file.body());
            if (chars > NoteLinkProperties.MAX_BODY_CHARS) {
                if (noteId != null) linkedNotes.seen(userId, noteId, seq);
                results.add(Result.skipped(file.path(), "too_large", noteId));
                continue;
            }
            Boolean tooLong = chars > NoteLinkProperties.MAX_ANALYZABLE_CHARS ? Boolean.TRUE : null;
            if (noteId != null) {
                Note note = notes.findByIdAndUserId(noteId, userId).orElseThrow();
                boolean bodyChanged = !note.getBody().equals(file.body());
                note.syncBody(file.body(), file.sha256(), file.modifiedAt(), seq, now);
                notes.saveAndFlush(note);
                // 편집기에서 본문을 고쳤을 때와 같다. 근거 문장이 사라진 추천은 근거 소실이 된다.
                invalidation.noteChanged(userId, noteId, bodyChanged);
                results.add(new Result(file.path(), NoteLinkSyncFileResultsResponse.UPDATED, noteId, null, tooLong));
                changed = true;
                continue;
            }
            String title = freeTitle(userId, file, topicCache);
            if (title == null) {
                results.add(Result.skipped(file.path(), "title_conflict", null));
                continue;
            }
            if (noteCount + 1 > properties.notes()) {
                throw new ApiException(ErrorCode.UPLOAD_LIMIT_EXCEEDED, "연결 하나에 넣을 수 있는 노트 수를 넘었습니다.");
            }
            UUID topicId = topic(userId, file, topicCache, true);
            Note note = Note.linked(userId, topicId, title, file.body(), link.getId(), file.path(), file.sha256(), file.modifiedAt(), seq, now);
            notes.saveAndFlush(note);
            noteCount++;
            results.add(new Result(file.path(), NoteLinkSyncFileResultsResponse.CREATED, note.getId(), null, tooLong));
            changed = true;
        }
        // 비슷한 개념 추천의 한가할 때 채우기가 쉬고 있으면 깨운다(꺼져 있으면 아무 일도 하지 않는다).
        if (changed) analogyIndex.wake();
        return new NoteLinkSyncFileResultsResponse(results);
    }

    /** 새 노트의 제목. 같은 주제에 같은 제목이 있으면 " (1)"부터 " (99)"까지 빈 가장 작은 번호를 붙이고, 자리가 없거나 200자를 넘으면 null. */
    private String freeTitle(UUID userId, SyncFile file, Map<String, UUID> topicCache) {
        String base = file.title();
        UUID topicId = topic(userId, file, topicCache, false);
        // 아직 없는 주제에는 노트가 없으므로 그대로 쓴다.
        if (topicId == null && !file.folders().isEmpty()) return base;
        if (!notes.titleExists(userId, topicId, base, new UUID(0, 0))) return base;
        for (int number = 1; number <= MAX_TITLE_NUMBER; number++) {
            String candidate = base + " (" + number + ")";
            if (SyncFiles.chars(candidate) > SyncFiles.MAX_TITLE_CHARS) return null;
            if (!notes.titleExists(userId, topicId, candidate, new UUID(0, 0))) return candidate;
        }
        return null;
    }

    /** 파일이 놓일 주제. 바로 아래 파일은 미분류(null)다. create가 false면 아직 없는 주제에서 null이다. */
    private UUID topic(UUID userId, SyncFile file, Map<String, UUID> cache, boolean create) {
        UUID parent = null;
        StringBuilder key = new StringBuilder();
        for (String folder : file.folders()) {
            key.append('/').append(folder);
            UUID known = cache.get(key.toString());
            if (known == null) {
                known = topics.childForSync(userId, parent, folder, create);
                if (known == null) return null;
                cache.put(key.toString(), known);
            }
            parent = known;
        }
        return parent;
    }

    private JsonNode read(byte[] body) {
        if (body == null || body.length == 0) throw TextValidation.invalid("files", "invalid", "파일 목록을 보내세요.");
        try {
            return mapper.readTree(body);
        } catch (JacksonException malformed) {
            throw TextValidation.invalid("body", "invalid", "요청 형식이 올바르지 않습니다.");
        }
    }
}
