package com.example.capstone.note.service;

import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.analysis.service.AnalogyIndexService;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.note.domain.Note;
import com.example.capstone.note.repository.NoteRepository;
import com.example.capstone.topic.domain.Topic;
import com.example.capstone.topic.service.TopicService;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 예시 노트(연결한 노트 제안, docs #63). 팀이 쓴 묶음을 이 계정에 복사해 넣고 한 번에 지운다.
 * 넣기는 분석 작업을 만들지 않는다(앱이 이어서 일괄 접수를 보낸다). 모든 변경은 토큰의 사용자 것에만 닿는다.
 */
@Service
public class ExampleNoteService {
    /** 넣기의 결과. created는 이번 요청이 노트를 하나라도 넣었는지다. 이미 예시 노트가 있어 더 넣지 않았거나 모두 같은 제목 충돌로 건너뛰었으면 false다. */
    public record Installed(int noteCount, boolean created) { }

    private final NoteRepository notes;
    private final TopicService topics;
    private final NoteService noteService;
    private final AppUserRepository users;
    private final FeatureFlagService features;
    private final AnalogyIndexService analogyIndex;
    private final ExampleNoteCatalog catalog;
    private final Clock clock;
    public ExampleNoteService(NoteRepository notes, TopicService topics, NoteService noteService, AppUserRepository users,
            FeatureFlagService features, AnalogyIndexService analogyIndex, ExampleNoteCatalog catalog, Clock clock) {
        this.notes = notes; this.topics = topics; this.noteService = noteService; this.users = users;
        this.features = features; this.analogyIndex = analogyIndex; this.catalog = catalog; this.clock = clock;
    }

    /**
     * 과목마다 최상위 주제를 만들고(같은 이름의 최상위 주제가 있으면 그 주제에 넣고) 노트를 복사한다. 같은 주제에 같은 제목의 노트가 있으면
     * 그 노트는 넣지 않고 덮어쓰지도 않는다. 이미 예시 노트가 하나라도 있으면 더 넣지 않는다. 묶음의 모든 노트가 제목 충돌로 건너뛰어져
     * 하나도 넣지 못한 경우도 넣은 것이 없으므로 created=false(200, noteCount 0)다. connections_home이 꺼진 계정은 404다.
     */
    @Transactional
    public Installed install(UUID userId) {
        features.requireFor(FeatureFlag.CONNECTIONS_HOME, userId);
        lock(userId);
        if (notes.existsByUserIdAndExampleSetIsNotNull(userId)) {
            return new Installed((int) notes.countByUserIdAndExampleSetIsNotNull(userId), false);
        }
        ExampleNoteCatalog.Bundle bundle = catalog.bundle();
        int saved = 0;
        for (ExampleNoteCatalog.Subject subject : bundle.subjects()) {
            Topic topic = topics.rootForExample(userId, subject.name(), bundle.set());
            for (ExampleNoteCatalog.Entry entry : subject.notes()) {
                if (notes.titleExists(userId, topic.getId(), entry.title(), new UUID(0, 0))) { continue; }
                Note note = new Note(userId, topic.getId(), entry.title(), entry.body(), clock.instant());
                note.markExample(bundle.set());
                notes.saveAndFlush(note);
                saved++;
            }
        }
        // 비슷한 개념 추천의 한가할 때 채우기가 쉬고 있으면 깨운다(꺼져 있으면 아무 일도 하지 않는다).
        analogyIndex.wake();
        return new Installed((int) notes.countByUserIdAndExampleSetIsNotNull(userId), saved > 0);
    }

    /**
     * 이 계정의 예시 노트를 사용자가 고친 것까지 모두 지운다. 노트마다 노트 하나를 지울 때와 같은 규칙으로 처리하고,
     * 넣기가 만든 주제는 노트와 하위 주제가 없을 때만 함께 지운다. 플래그를 보지 않고, 예시 노트가 없으면 아무것도 하지 않는다.
     * 분석 근거가 붙은 노트가 하나라도 있으면 지금은 노트 삭제의 409 NOTE_DELETE_BLOCKED가 전체를 되돌려 아무것도 지워지지 않는다.
     * 근거로 쓰인 노트의 삭제를 허용하는 변경이 병합되면 같은 경로로 지워지므로, 그 변경보다 먼저 connections_home을 켜지 않는다.
     */
    @Transactional
    public void deleteAll(UUID userId) {
        lock(userId);
        for (Note note : notes.findByUserIdAndExampleSetIsNotNullOrderByCreatedAtAscIdAsc(userId)) {
            noteService.delete(userId, note.getId());
        }
        topics.removeEmptyExampleTopics(userId);
    }

    private void lock(UUID userId) {
        users.lockById(userId).orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다."));
    }
}
