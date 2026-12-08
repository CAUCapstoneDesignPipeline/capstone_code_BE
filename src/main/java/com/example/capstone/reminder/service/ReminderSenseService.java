package com.example.capstone.reminder.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.reminder.client.ReminderSenseClient;
import com.example.capstone.reminder.config.ReminderSenseProperties;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;
import com.example.capstone.reminder.domain.ReminderSense;
import com.example.capstone.reminder.repository.ReminderSenseDecisionRepository;
import com.example.capstone.reminder.repository.ReminderSenseRunRepository;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 다른 뜻 판정 실행(docs #77, api/rules.md "판정 흐름"). 판정 전용 worker가 대기 행 하나를 선점해 이 서비스로 끝까지 돌린다.
 * <ol>
 *   <li>선점({@link #claim}): 살아 있다는 표시가 끊긴 실행을 되살린 뒤 가장 오래된 대기 행을 실행 중으로 바꾼다. 노트 소유자의 reminder 플래그가
 *       꺼졌으면 AI를 부르지 않고 skipped·DISABLED로 닫는다.</li>
 *   <li>실행({@link #run}): AI 호출 설정이 없거나 운영 차단이면 skipped·UNAVAILABLE. 그 노트의 판정 쌍을 다시 계산해 쓸 수 있는 판정(같은 해시, 같은
 *       질문 판)이 없는 것만 표시 순서로 고르고, 표기가 겹치는 쌍은 앞의 것만 두어 앞에서 maxPairs개까지 묻는다. 물을 쌍이 없으면 AI를 부르지 않고
 *       completed(pairs 0). 요청 하나를 전용 client로 보내고 계약의 실패 표대로 건너뛰거나 한 번 더 보내거나 실패로 닫는다.</li>
 *   <li>저장: 응답을 검증한 뒤(스키마, context, 쌍마다 하나·같은 순서, meta의 profile·질문 판) 한 트랜잭션에서 사용자 행과 실행 행을 잠그고 판정 쌍을
 *       다시 계산해 예전 노트와 해시가 요청 때와 같은 쌍만 저장한다. 빠진 쌍이 있으면 partial·STALE, 없으면 completed.</li>
 * </ol>
 * 실행의 마감은 선점한 때부터 runLimit(계약 120초)이다. AI 호출은 두 번까지이고 호출 하나의 제한은 min(callSeconds, 남은 시간)이다. 마감을 넘기면
 * failed·TIMEOUT으로 닫고 다시 대기로 돌리지 않는다. 표시를 잃었으면(다시 대기로 돌았거나 노트가 지워짐) 아무것도 적지 않는다.
 * AI에 보내는 요청에는 쌍마다 키워드의 표기, 두 노트의 최상위 주제 이름·제목·문장만 싣고 사용자 id·노트 id·노트 전문은 싣지 않는다.
 * 로그에는 문장·키워드·제목을 남기지 않는다(종류와 추적 id만).
 */
@Service
public class ReminderSenseService {
    private static final Logger log = LoggerFactory.getLogger(ReminderSenseService.class);
    /** AI 응답의 meta.profileVersion. */
    public static final String PROFILE = "reminder-sense-decisions-1";
    /** 미분류 노트의 주제 이름(계약). */
    public static final String UNCLASSIFIED = "미분류";
    /** 키워드·주제 이름·제목의 길이 상한(내부 계약, 코드 포인트). 넘는 쌍은 묻지 않는다. */
    static final int TEXT_LIMIT = 400;

    static final String COMPLETED = "completed";
    static final String PARTIAL = "partial";
    static final String SKIPPED = "skipped";
    static final String FAILED = "failed";

    private final ReminderSenseRunRepository runs;
    private final ReminderSenseDecisionRepository decisions;
    private final ReminderService reminders;
    private final com.example.capstone.reminder.repository.ReminderSourceRepository sources;
    private final FeatureFlagService features;
    private final AppUserRepository users;
    private final ReminderCriteria criteria;
    private final ReminderSenseClient client;
    private final ReminderSenseProperties properties;
    private final ObjectMapper mapper;
    private final TransactionTemplate write;
    private final TransactionTemplate read;

    public ReminderSenseService(ReminderSenseRunRepository runs, ReminderSenseDecisionRepository decisions, ReminderService reminders,
            com.example.capstone.reminder.repository.ReminderSourceRepository sources, FeatureFlagService features,
            AppUserRepository users, ReminderCriteria criteria, ReminderSenseClient client, ReminderSenseProperties properties, ObjectMapper mapper,
            PlatformTransactionManager transactions) {
        this.runs = runs;
        this.decisions = decisions;
        this.reminders = reminders;
        this.sources = sources;
        this.features = features;
        this.users = users;
        this.criteria = criteria;
        this.client = client;
        this.properties = properties;
        this.mapper = mapper;
        this.write = new TransactionTemplate(transactions);
        this.read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /**
     * 선점한 실행. runId는 AI 요청의 context.runId, attemptId는 이 선점 동안의 X-Attempt-Id다(둘 다 이번에 새로 발급한 UUID이고 노트·사용자 id가 아니다).
     * deadline은 System.nanoTime 기준의 마감이다. closed가 null이 아니면 선점하면서 바로 닫은 이유다.
     * abandoned는 표시를 잃었거나 서버가 내려가 이 실행자가 더 쓰지 않아야 할 때 켠다.
     */
    public record Claimed(UUID userId, UUID noteId, UUID runId, UUID token, UUID attemptId, long deadline, String closed, AtomicBoolean abandoned) {
        public void abandon() {
            abandoned.set(true);
        }

        public boolean lost() {
            return abandoned.get();
        }

        boolean expired() {
            return System.nanoTime() - deadline >= 0;
        }

        long remainingNanos() {
            return deadline - System.nanoTime();
        }
    }

    /** 이 실행자가 표시를 잃었다(다시 대기로 돌았거나 노트·계정이 지워짐). 아무것도 적지 않고 멈춘다. */
    public static final class LeaseLostException extends RuntimeException {
        public LeaseLostException() {
            super("Reminder sense run lease lost", null, false, false);
        }
    }

    /**
     * 표시가 끊긴 실행을 되살린 뒤(두 번 되돌린 행은 failed·LEASE_EXPIRED) 가장 오래된 대기 행을 선점한다. 선점할 것이 없으면 null이다.
     * 노트 소유자의 reminder 플래그가 꺼져 있으면 skipped·DISABLED로 바로 닫는다.
     */
    @Transactional
    public Claimed claim() {
        runs.recover();
        UUID token = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        JsonNode row = runs.claim(token, run);
        if (row == null) {
            return null;
        }
        long deadline = System.nanoTime() + properties.deadline().toNanos();
        UUID user = UUID.fromString(row.path("userId").asString());
        UUID note = UUID.fromString(row.path("noteId").asString());
        String closed = null;
        if (!features.reminderEnabled(user)) {
            runs.close(user, note, token, SKIPPED, "DISABLED", 0, 0, null, null);
            closed = "DISABLED";
        }
        return new Claimed(user, note, run, token, UUID.randomUUID(), deadline, closed, new AtomicBoolean(closed != null));
    }

    @Transactional
    public boolean heartbeat(Claimed run) {
        return runs.heartbeat(run.userId(), run.noteId(), run.token());
    }

    /** 서버가 내려갈 때 놓은 실행을 대기로 되돌린다. */
    @Transactional
    public boolean release(Claimed run) {
        return runs.release(run.userId(), run.noteId(), run.token());
    }

    /** 끝난 상태로 닫는다(표시를 잃었으면 바꾸지 않고 false). */
    public boolean close(Claimed run, String status, String reason, int pairs, int decided, Long inputTokens, Long outputTokens) {
        Boolean closed = write.execute(s -> runs.close(run.userId(), run.noteId(), run.token(), status, reason, pairs, decided, inputTokens, outputTokens));
        return Boolean.TRUE.equals(closed);
    }

    /** AI에 묻는 쌍 하나. item은 요청의 pairs 항목 그대로다. */
    record Asked(UUID pairId, String key, String sourceNoteId, String sentenceSha256, ObjectNode item) {
    }

    /**
     * 선점한 실행을 끝까지 돌리고 끝난 상태로 닫는다. 표시를 잃었으면 적지 않고 돌아온다. 예상하지 못한 오류는 failed·INTERNAL로 닫는다.
     * InterruptedException이 나면 인터럽트 표시를 되살리고 적지 않고 돌아온다.
     */
    public void run(Claimed run) {
        if (run.closed() != null || run.lost()) {
            return;
        }
        int asked = 0;
        try {
            asked = execute(run);
        } catch (LeaseLostException lost) {
            // 다시 대기로 돌았거나 노트가 지워졌다. 쓰지 않는다.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            log.warn("다른 뜻 판정 실행이 예상하지 못한 오류로 끝났다: {} run={}", failure.getClass().getName(), run.runId());
            if (!run.lost()) {
                try {
                    close(run, FAILED, "INTERNAL", asked, 0, null, null);
                } catch (RuntimeException closing) {
                    log.warn("다른 뜻 판정 실행을 닫지 못했다: {} run={}", closing.getClass().getName(), run.runId());
                }
            }
        }
    }

    /** 실행 본체. 물은 쌍의 수를 준다. */
    private int execute(Claimed run) throws InterruptedException {
        // 판정 사용 설정은 worker가 선점하기 전에 본다(서버가 뜰 때 한 번 읽는 값이라 실행 중에 바뀌지 않는다).
        ReminderCriteriaConfig.SenseDecision setting = criteria.config().senseDecision();
        if (!client.permitted()) {
            finish(run, SKIPPED, "UNAVAILABLE", 0, 0, null, null);
            return 0;
        }
        List<Asked> asked;
        try {
            asked = plan(run, setting.promptVersion());
        } catch (ReminderCriteria.RegexTimeoutException timeout) {
            log.warn("다른 뜻 판정 쌍의 정규식이 시간 상한을 넘었다. run={}", run.runId());
            finish(run, FAILED, "INTERNAL", 0, 0, null, null);
            return 0;
        }
        if (asked.isEmpty()) {
            finish(run, COMPLETED, null, 0, 0, null, null);
            return 0;
        }
        ObjectNode payload = mapper.createObjectNode();
        UUID callId = UUID.randomUUID();
        payload.putObject("context").put("runId", run.runId().toString()).put("attemptId", run.attemptId().toString()).put("callId", callId.toString());
        ArrayNode items = payload.putArray("pairs");
        asked.forEach(a -> items.add(a.item()));
        byte[] body;
        try {
            body = client.body(payload);
        } catch (AiCallException invalid) {
            // 맞춘 값으로 만든 요청이 스키마에 어긋나면 보내지 않는다(쌍마다 미리 걸렀으므로 생기지 않아야 한다).
            finish(run, FAILED, "INTERNAL", 0, 0, null, null);
            return 0;
        }
        int pairs = asked.size();
        JsonNode response = null;
        for (int attempt = 1; attempt <= 2 && response == null; attempt++) {
            if (run.lost()) {
                throw new LeaseLostException();
            }
            if (run.expired()) {
                finish(run, FAILED, "TIMEOUT", pairs, 0, null, null);
                return pairs;
            }
            if (!client.permitted()) {
                finish(run, SKIPPED, "UNAVAILABLE", pairs, 0, null, null);
                return pairs;
            }
            Duration limit = Duration.ofNanos(Math.min(properties.call().toNanos(), Math.max(1, run.remainingNanos())));
            ReminderSenseClient.Reply reply;
            try {
                reply = client.send(body, run.attemptId(), callId, limit, run::lost);
            } catch (ReminderSenseClient.Cancelled cancelled) {
                throw new LeaseLostException();
            } catch (ReminderSenseClient.Timeout | ReminderSenseClient.Unreachable failed) {
                if (run.expired()) {
                    finish(run, FAILED, "TIMEOUT", pairs, 0, null, null);
                    return pairs;
                }
                if (attempt == 2) {
                    finish(run, FAILED, "AI_ERROR", pairs, 0, null, null);
                    return pairs;
                }
                continue;
            }
            int status = reply.status();
            if (status == 200) {
                if (reply.json() == null || !valid(reply.json(), payload, asked, setting.promptVersion())) {
                    finish(run, FAILED, "INVALID_RESPONSE", pairs, 0, null, null);
                    return pairs;
                }
                response = reply.json();
            } else if (status == 503 || status == 404 || status == 405) {
                finish(run, SKIPPED, "UNAVAILABLE", pairs, 0, null, null);
                return pairs;
            } else if (status == 429 || status == 500 || status == 504 || (status == 502 && "MODEL_PROVIDER_ERROR".equals(reply.errorCode()))) {
                if (attempt == 2) {
                    finish(run, FAILED, "AI_ERROR", pairs, 0, null, null);
                    return pairs;
                }
                if (status == 429 && reply.retryAfterSeconds() > 0 && !pause(run, TimeUnit.SECONDS.toNanos(reply.retryAfterSeconds()))) {
                    if (run.lost()) {
                        throw new LeaseLostException();
                    }
                    finish(run, FAILED, "TIMEOUT", pairs, 0, null, null);
                    return pairs;
                }
            } else {
                finish(run, FAILED, "AI_ERROR", pairs, 0, null, null);
                return pairs;
            }
        }
        if (run.lost()) {
            throw new LeaseLostException();
        }
        if (run.expired()) {
            finish(run, FAILED, "TIMEOUT", pairs, 0, null, null);
            return pairs;
        }
        save(run, asked, response, setting.promptVersion());
        return pairs;
    }

    /** 끝난 상태로 닫는다. 표시를 잃었으면 LeaseLostException. */
    private void finish(Claimed run, String status, String reason, int pairs, int decided, Long inputTokens, Long outputTokens) {
        if (!close(run, status, reason, pairs, decided, inputTokens, outputTokens)) {
            throw new LeaseLostException();
        }
    }

    /** Retry-After만큼 기다린다. 마감 전에 다 기다렸으면 true, 마감에 닿았거나 표시를 잃었으면 false다. */
    private static boolean pause(Claimed run, long nanos) throws InterruptedException {
        long until = System.nanoTime() + nanos;
        while (System.nanoTime() - until < 0) {
            if (run.lost() || run.expired()) {
                return false;
            }
            Thread.sleep(Math.max(1, Math.min(100, TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime()))));
        }
        return !run.expired();
    }

    /**
     * 물을 쌍: 판정 쌍(표시 순서) 가운데 쓸 수 있는 판정이 없는 것. 맞춘 값이 계약의 길이를 벗어나는 쌍과 표기가 앞의 쌍과 겹치는 쌍은 빼고 앞에서 maxPairs개.
     * 판정 쌍과 저장된 판정은 한 시점의 DB(REPEATABLE READ)로 읽는다.
     */
    private List<Asked> plan(Claimed run, String promptVersion) {
        record Loaded(ReminderService.SensePairs pairs, List<ReminderSense.Decision> stored) {
        }
        Loaded loaded = read.execute(s -> new Loaded(reminders.computeSensePairs(run.userId(), run.noteId()), decisions.forNote(run.userId(), run.noteId())));
        ReminderService.SenseNote current = loaded.pairs().notes().get(run.noteId().toString());
        List<Asked> out = new ArrayList<>();
        if (current == null) {
            return out;
        }
        Set<String> keywords = new HashSet<>();
        for (ReminderCriteria.SensePair pair : ReminderSense.undecided(loaded.pairs().pairs(), loaded.stored(), promptVersion)) {
            if (out.size() >= properties.pairs()) {
                break;
            }
            ReminderService.SenseNote source = loaded.pairs().notes().get(pair.source().noteId());
            String keyword = ReminderSense.oneLine(pair.label());
            ObjectNode now = side(current, pair.currentSentence());
            ObjectNode earlier = source == null ? null : side(source, pair.source().text());
            // AI가 400으로 거절하는 값(길이, 제어 문자, 키워드의 큰따옴표, 접어서 겹치는 키워드)이 든 쌍은 빼서 요청 전체가 거절되지 않게 한다.
            // 뺀 쌍은 판정 없이 남아 조회가 지금의 계산(6번 기준)으로 정한다.
            if (!fits(keyword, TEXT_LIMIT) || !ReminderSense.acceptableKeyword(keyword) || now == null || earlier == null
                    || !keywords.add(ReminderSense.foldKeyword(keyword))) {
                continue;
            }
            UUID pairId = UUID.randomUUID();
            ObjectNode item = mapper.createObjectNode().put("pairId", pairId.toString()).put("keyword", keyword);
            item.set("current", now);
            item.set("earlier", earlier);
            out.add(new Asked(pairId, pair.key(), pair.source().noteId(), pair.sentenceSha256(), item));
        }
        return out;
    }

    /** 쌍의 한쪽: 최상위 주제 이름(미분류는 "미분류"), 가장 최근 성공한 분석이 본 제목, 맞춘 문장. 계약의 길이를 벗어나면 null. */
    private ObjectNode side(ReminderService.SenseNote note, String sentence) {
        String topic = ReminderSense.oneLine(note.topicName() == null ? UNCLASSIFIED : note.topicName());
        String title = ReminderSense.oneLine(note.title() == null ? "" : note.title());
        String text = ReminderSense.fit(sentence);
        if (!fits(topic, TEXT_LIMIT) || !fits(title, TEXT_LIMIT) || !fits(text, ReminderSense.SENTENCE_LIMIT)
                || !ReminderSense.acceptableText(topic) || !ReminderSense.acceptableText(title) || !ReminderSense.acceptableText(text)) {
            return null;
        }
        return mapper.createObjectNode().put("topicName", topic).put("title", title).put("sentence", text);
    }

    private static boolean fits(String text, int limit) {
        int n = text.codePointCount(0, text.length());
        return n >= 1 && n <= limit;
    }

    /** 내부 계약의 "BE 검증": 스키마, context가 요청과 같음, 쌍마다 하나·같은 순서, 두 확률 0~1(스키마), meta의 profile과 질문 판. */
    private boolean valid(JsonNode response, JsonNode payload, List<Asked> asked, String promptVersion) {
        if (!client.validResponse(response) || !response.path("context").equals(payload.path("context"))) {
            return false;
        }
        JsonNode list = response.path("decisions");
        if (list.size() != asked.size()) {
            return false;
        }
        for (int i = 0; i < asked.size(); i++) {
            UUID id;
            try {
                id = UUID.fromString(list.get(i).path("pairId").asString());
            } catch (IllegalArgumentException malformed) {
                return false;
            }
            if (!id.equals(asked.get(i).pairId())) {
                return false;
            }
        }
        JsonNode meta = response.path("meta");
        return PROFILE.equals(meta.path("profileVersion").asString()) && meta.path("promptVersion").isString()
                && promptVersion.equals(meta.path("promptVersion").asString());
    }

    /**
     * 판정을 저장하고 실행을 닫는다. 판정 쌍의 재계산(요약 조회, 본문 읽기, 정규식)은 잠금 없이 한 시점의 DB로 먼저 하고, 그때 두 노트의 상태(쓰는 분석 snapshot과 지금 본문의 해시)를
     * 함께 적어 둔다. 그 뒤 한 트랜잭션에서 분석 작업의 게시·노트 삭제와 같은 순서로 사용자 행과 실행 행을 잠그고, 두 노트가 아직 있고 상태가 재계산 때와 같은지만 다시 본다
     * (두 노트만 읽고 정규식은 돌리지 않는다). 예전 노트와 해시가 요청 때와 같고 두 노트의 상태가 그대로인 쌍만 저장한다(나머지는 STALE).
     * 표시를 잃었거나 닫지 못하면 아무것도 쓰지 않고(트랜잭션을 되돌린다) LeaseLostException이다.
     */
    private void save(Claimed run, List<Asked> asked, JsonNode response, String promptVersion) {
        JsonNode usage = response.path("usage");
        Long input = usage.isObject() ? usage.path("inputTokens").asLong() : null;
        Long output = usage.isObject() ? usage.path("outputTokens").asLong() : null;
        String model = response.path("meta").path("model").asString();
        JsonNode list = response.path("decisions");
        Set<UUID> involved = new HashSet<>();
        involved.add(run.noteId());
        asked.forEach(a -> involved.add(UUID.fromString(a.sourceNoteId())));
        record Checked(Map<String, ReminderCriteria.SensePair> pairs, Map<String, String> states) {
        }
        Checked before;
        try {
            before = read.execute(s -> {
                Map<String, ReminderCriteria.SensePair> now = new HashMap<>();
                reminders.computeSensePairs(run.userId(), run.noteId()).pairs().forEach(p -> now.put(p.key(), p));
                return new Checked(now, sources.states(run.userId(), involved));
            });
        } catch (ReminderCriteria.RegexTimeoutException timeout) {
            log.warn("다른 뜻 판정을 저장하기 전 다시 계산한 정규식이 시간 상한을 넘었다. run={}", run.runId());
            finish(run, FAILED, "INTERNAL", asked.size(), 0, input, output);
            return;
        }
        if (run.lost()) {
            throw new LeaseLostException();
        }
        write.executeWithoutResult(status -> {
            if (users.lockById(run.userId()).isEmpty() || !runs.lockLive(run.userId(), run.noteId(), run.token())) {
                throw new LeaseLostException();
            }
            Map<String, String> states = sources.states(run.userId(), involved);
            String current = before.states().get(run.noteId().toString());
            boolean currentSame = current != null && current.equals(states.get(run.noteId().toString()));
            int saved = 0;
            for (int i = 0; i < asked.size(); i++) {
                Asked a = asked.get(i);
                ReminderCriteria.SensePair pair = before.pairs().get(a.key());
                String source = before.states().get(a.sourceNoteId());
                if (!currentSame || pair == null || !pair.source().noteId().equals(a.sourceNoteId()) || !pair.sentenceSha256().equals(a.sentenceSha256())
                        || source == null || !source.equals(states.get(a.sourceNoteId()))) {
                    continue;   // 문장이 바뀌었거나 노트가 지워졌다
                }
                JsonNode d = list.get(i);
                saved += decisions.save(run.userId(), run.noteId(), a.key(), UUID.fromString(a.sourceNoteId()), a.sentenceSha256(), promptVersion, model,
                        d.path("sense").asDouble(), d.path("explains").asDouble());
            }
            boolean stale = saved < asked.size();
            // 실행 행은 위에서 살아 있는 표시로 잠갔으므로 임대 시각을 다시 보지 않고 닫는다. 닫지 못하면 판정까지 되돌린다.
            if (!runs.closeLocked(run.userId(), run.noteId(), run.token(), stale ? PARTIAL : COMPLETED, stale ? "STALE" : null, asked.size(), saved, input, output)) {
                status.setRollbackOnly();
                throw new LeaseLostException();
            }
        });
    }
}
