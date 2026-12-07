package com.example.capstone.reminder.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.note.service.NoteService;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;
import com.example.capstone.reminder.domain.ReminderKeyword;
import com.example.capstone.reminder.domain.ReminderSense;
import com.example.capstone.reminder.dto.request.ReminderDismissalRequest;
import com.example.capstone.reminder.dto.request.ReminderEventRequest;
import com.example.capstone.reminder.dto.response.NoteRemindersResponse;
import com.example.capstone.reminder.dto.response.ReminderResponse;
import com.example.capstone.reminder.repository.ReminderDismissalRepository;
import com.example.capstone.reminder.repository.ReminderEventRepository;
import com.example.capstone.reminder.repository.ReminderSenseDecisionRepository;
import com.example.capstone.reminder.repository.ReminderSourceRepository;
import com.example.capstone.user.repository.AppUserRepository;

/** 전에 배운 내용 알림의 조회, 그만 보기, 열람 기록. 플래그 reminder가 이 계정에 꺼져 있으면 읽거나 쓰지 않는다. */
@Service
public class ReminderService {
    private static final Logger log = LoggerFactory.getLogger(ReminderService.class);
    /** 같은 key의 개념 항목을 합칠 때 남기는 언급 수(AI experiments/reminder/prepare.py의 to_record_concepts와 같다). */
    private static final int MERGED_MENTIONS = 20;
    private static final Comparator<ReminderCriteria.Mention> MENTION_ORDER =
            Comparator.comparingInt(ReminderCriteria.Mention::start).thenComparingInt(ReminderCriteria.Mention::end);

    private final FeatureFlagService features;
    private final AppUserRepository users;
    private final NoteService notes;
    private final ReminderDismissalRepository dismissals;
    private final ReminderEventRepository events;
    private final ReminderSourceRepository sources;
    private final ReminderCriteria criteria;
    private final ReminderSenseDecisionRepository decisions;

    public ReminderService(FeatureFlagService features, AppUserRepository users, NoteService notes, ReminderDismissalRepository dismissals,
            ReminderEventRepository events, ReminderSourceRepository sources, ReminderCriteria criteria, ReminderSenseDecisionRepository decisions) {
        this.features = features;
        this.users = users;
        this.notes = notes;
        this.dismissals = dismissals;
        this.events = events;
        this.sources = sources;
        this.criteria = criteria;
        this.decisions = decisions;
    }

    /**
     * 노트의 표시. 확인 순서는 노트 소유(없거나 남의 노트면 노트 조회와 같은 404) → 플래그다. 꺼진 계정과 분석된 적이 없는 노트는 빈 응답이다.
     * 여러 조회가 한 시점의 DB를 보도록 REPEATABLE READ로 읽는다(세는 데 쓴 노트가 본문을 읽기 전에 지워지거나 다시 분석되어도 어긋나지 않는다).
     * 기준의 정규식이 시간 상한을 넘으면 오류 대신 표시 없이(noteVersion은 그대로) 답한다. 표시를 못 그리는 편이 편집기에 오류를 내는 것보다 낫다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public NoteRemindersResponse list(UUID user, UUID noteId) {
        notes.requireOwned(user, noteId);
        if (!features.reminderEnabled(user)) {
            return NoteRemindersResponse.empty(noteId);
        }
        List<ReminderCriteria.Keys> all = summaries(user);
        ReminderCriteria.Corpus corpus = new ReminderCriteria.Corpus(all);
        String current = noteId.toString();
        if (!corpus.contains(current)) {
            return NoteRemindersResponse.empty(noteId);   // 분석된 적이 없다
        }
        Set<String> dismissed = new HashSet<>(dismissals.keywordKeys(user));
        // 판정 사용 설정이 꺼져 있으면 저장된 판정을 읽지 않는다(아래 계산은 판정을 모르던 때와 같다). 켜져 있으면 이 사용자·이 노트의 판정만 읽는다.
        Map<List<String>, ReminderSense.Decision> stored = criteria.config().senseDecision().enabled()
                ? ReminderSense.byPair(decisions.forNote(user, noteId)) : Map.of();
        Set<UUID> wanted = new HashSet<>();
        wanted.add(noteId);
        // 판정이 있으면 6번 기준 없이 고른 예전 노트의 본문까지 읽는다
        (stored.isEmpty() ? criteria.sources(current, corpus, dismissed) : criteria.senseSources(current, corpus, dismissed))
                .forEach(id -> wanted.add(UUID.fromString(id)));
        Map<String, SourceNote> records = new LinkedHashMap<>();
        Map<String, ReminderCriteria.Note> details = new LinkedHashMap<>();
        load(user, wanted, all, records, details);
        List<ReminderCriteria.Mark> marks;
        try {
            marks = stored.isEmpty() ? criteria.marks(details.get(current), corpus, details, dismissed)
                    : criteria.marks(details.get(current), corpus, details, dismissed, stored);
        } catch (ReminderCriteria.RegexTimeoutException timeout) {
            // 노트 본문은 남기지 않는다
            log.warn("전에 배운 내용 알림의 정규식이 시간 상한을 넘어 표시 없이 답했다. note={}", noteId);
            marks = List.of();
        }
        List<ReminderResponse> items = marks.stream().map(mark -> {
            SourceNote source = records.get(mark.source().noteId());
            return new ReminderResponse(mark.label(), mark.key(), mark.current().start(), mark.current().end(), mark.current().surface(), mark.timing(),
                    new ReminderResponse.Source(UUID.fromString(mark.source().noteId()), source.title(),
                            source.topicId() == null ? null : UUID.fromString(source.topicId()), source.topicName(), source.noteVersion(),
                            mark.source().start(), mark.source().end(), mark.source().text()));
        }).toList();
        return new NoteRemindersResponse(noteId, records.get(current).noteVersion(), items);
    }

    /** 고른 노트의 분석 snapshot과 지금 노트 행을 읽어 응답에 쓰는 값(records)과 기준의 노트(details)를 채운다. 지워진 노트는 빠진다. */
    private void load(UUID user, Set<UUID> wanted, List<ReminderCriteria.Keys> all, Map<String, SourceNote> records, Map<String, ReminderCriteria.Note> details) {
        Map<String, ReminderCriteria.Keys> summaries = new HashMap<>();
        all.forEach(k -> summaries.put(k.id(), k));
        for (JsonNode row : sources.notes(user, wanted)) {
            ReminderCriteria.Keys summary = summaries.get(row.path("noteId").asString());
            if (summary == null) {
                continue;   // 세는 데 쓴 요약을 읽은 뒤 분석된 노트(같은 트랜잭션의 한 시점에서 읽으면 생기지 않는다)
            }
            SourceNote record = new SourceNote(row.path("noteVersion").asInt(), row.path("title").asString(), text(row.path("topicId")),
                    text(row.path("topicName")), row.path("snapshotTitle").asString());
            records.put(summary.id(), record);
            details.put(summary.id(), new ReminderCriteria.Note(summary.id(), summary.topic(), summary.when(), row.path("snapshotTitle").asString(),
                    row.path("snapshotBody").asString(), concepts(row.path("concepts")), row.path("body").asString()));
        }
    }

    /** AI에 보내는 노트 쪽 값: 최상위 주제 이름(미분류는 null)과 가장 최근 성공한 분석이 본 제목. */
    public record SenseNote(String topicName, String title) {
    }

    /** 지금 노트의 판정 쌍(표시 순서)과 쌍에 든 노트의 AI에 보내는 값(노트 id 문자열 → 값). 분석된 적이 없는 노트는 둘 다 비어 있다. */
    public record SensePairs(List<ReminderCriteria.SensePair> pairs, Map<String, SenseNote> notes) {
        public SensePairs {
            pairs = List.copyOf(pairs);
            notes = Map.copyOf(notes);
        }
    }

    /**
     * 다른 뜻 판정 쌍(docs #77, api/rules.md "켜져 있을 때의 계산 차례"의 1·2). 조회와 같은 기록(세는 데 쓰는 키, 고른 노트의 분석 snapshot과 지금 본문,
     * 그만 보기)으로 {@link ReminderCriteria#sensePairs}를 부른다. 플래그와 판정 사용 설정은 보지 않는다(부르는 쪽이 본다).
     * 트랜잭션을 열지 않으므로 부르는 쪽의 트랜잭션 안에서 부른다. 정규식이 시간 상한을 넘으면 {@link ReminderCriteria.RegexTimeoutException}이다.
     */
    public SensePairs computeSensePairs(UUID user, UUID noteId) {
        List<ReminderCriteria.Keys> all = summaries(user);
        ReminderCriteria.Corpus corpus = new ReminderCriteria.Corpus(all);
        String current = noteId.toString();
        if (!corpus.contains(current)) {
            return new SensePairs(List.of(), Map.of());
        }
        Set<String> dismissed = new HashSet<>(dismissals.keywordKeys(user));
        Set<UUID> wanted = new HashSet<>();
        wanted.add(noteId);
        criteria.senseSources(current, corpus, dismissed).forEach(id -> wanted.add(UUID.fromString(id)));
        Map<String, SourceNote> records = new LinkedHashMap<>();
        Map<String, ReminderCriteria.Note> details = new LinkedHashMap<>();
        load(user, wanted, all, records, details);
        if (!details.containsKey(current)) {
            return new SensePairs(List.of(), Map.of());
        }
        List<ReminderCriteria.SensePair> pairs = criteria.sensePairs(details.get(current), corpus, details, dismissed);
        Map<String, SenseNote> notes = new HashMap<>();
        records.forEach((id, record) -> notes.put(id, new SenseNote(record.topicName(), record.snapshotTitle())));
        return new SensePairs(pairs, notes);
    }

    /** {@link #computeSensePairs}를 한 시점의 DB로 읽는다(조회와 같은 REPEATABLE READ). */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SensePairs sensePairs(UUID user, UUID noteId) {
        return computeSensePairs(user, noteId);
    }

    /**
     * 세는 데 쓰는 노트 요약: 분석된 이 사용자의 노트마다 id, 최상위 주제, 시점, 키(노트 id 순). 시점은 기준 설정의 timing.source에 따라
     * 최상위 주제의 수강 학기 순번(학기를 적지 않은 주제와 미분류 노트는 null) 또는 노트 작성 시각(epoch 초)이다. 플래그는 보지 않는다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ReminderCriteria.Keys> summaries(UUID user) {
        boolean term = criteria.config().timingSource().equals(ReminderCriteriaConfig.TERM);
        List<ReminderCriteria.Keys> all = new ArrayList<>();
        for (JsonNode row : sources.keywords(user)) {
            List<String> keys = new ArrayList<>();
            for (JsonNode label : row.path("labels")) {
                String key = key(label.asString());
                if (key != null) {
                    keys.add(key);
                }
            }
            Long when;
            if (term) {
                JsonNode year = row.path("termYear");
                when = ReminderCriteria.termOrdinal(year.isNumber() ? Integer.valueOf(year.asInt()) : null, text(row.path("term")));
            } else {
                when = row.path("created").asLong();
            }
            all.add(new ReminderCriteria.Keys(row.path("noteId").asString(), text(row.path("topicId")), when, keys));
        }
        return all;
    }

    /** 응답에 쓰는 노트 값: 분석 snapshot의 version, 지금 제목, 최상위 주제, 분석 snapshot의 제목. */
    private record SourceNote(int noteVersion, String title, String topicId, String topicName, String snapshotTitle) {
    }

    /** 분석 결과의 키워드 이름 → 키. 비었거나 정규화한 키가 200자를 넘으면 쓰지 않는다(null). */
    private static String key(String label) {
        String key = ReminderKeyword.normalize(label);
        if (key.isEmpty() || key.codePointCount(0, key.length()) > ReminderKeyword.MAX_LENGTH) {
            return null;
        }
        return key;
    }

    /**
     * 개념 항목 → 기준의 개념. 키가 같은 항목은 하나로 합친다: 이름은 앞(항목 id 순)의 것, 언급은 위치 순으로 합쳐 앞의 20개
     * (실험이 노트 기록을 만들 때와 같다).
     */
    private static List<ReminderCriteria.Concept> concepts(JsonNode items) {
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, List<ReminderCriteria.Mention>> mentions = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        for (JsonNode item : items) {
            String label = item.path("label").asString();
            String key = key(label);
            if (key == null) {
                continue;
            }
            labels.putIfAbsent(key, label);
            counts.merge(key, 1, Integer::sum);
            List<ReminderCriteria.Mention> list = mentions.computeIfAbsent(key, k -> new ArrayList<>());
            for (JsonNode m : item.path("mentions")) {
                list.add(new ReminderCriteria.Mention(m.path("startOffset").asInt(), m.path("endOffset").asInt(), m.path("surface").asString()));
            }
        }
        List<ReminderCriteria.Concept> out = new ArrayList<>();
        labels.forEach((key, label) -> {
            List<ReminderCriteria.Mention> list = mentions.get(key);
            if (counts.get(key) > 1) {
                list = list.stream().sorted(MENTION_ORDER).limit(MERGED_MENTIONS).toList();
            }
            out.add(new ReminderCriteria.Concept(label, key, list));
        });
        return out;
    }

    private static String text(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? null : value.asString();
    }

    /** 꺼져 있으면 GET /graph/bridges가 꺼진 기능에 쓰는 응답과 같은 404다. 입력 검증보다 먼저 부른다. */
    @Transactional(readOnly = true)
    public void requireEnabled(UUID user) {
        if (!features.reminderEnabled(user)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "사용할 수 없는 기능입니다.");
        }
    }

    /** 이미 그만 보기로 한 키워드여도 같다(멱등). */
    @Transactional
    public void dismiss(UUID user, ReminderDismissalRequest request) {
        // 토큰이 살아 있는 동안 계정이 지워졌으면 외래 키 오류 대신 인증 오류로 답한다.
        if (!users.existsById(user)) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED, "로그인이 필요합니다.");
        }
        dismissals.add(user, request.keywordKey());
    }

    /** 같은 열람을 다시 보내면 한 건 더 기록한다. 두 노트 가운데 내 것이 아닌 것이 있으면 어느 쪽인지 알리지 않는 404다. */
    @Transactional
    public void record(UUID user, ReminderEventRequest request) {
        int added = events.add(UUID.randomUUID(), user, request.noteId(), request.sourceNoteId(), request.keywordKey(), request.type());
        if (added == 0) {
            throw new ApiException(ErrorCode.NOT_FOUND, "삭제된 노트입니다");
        }
    }
}
