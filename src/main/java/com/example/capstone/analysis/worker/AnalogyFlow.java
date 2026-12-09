package com.example.capstone.analysis.worker;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiCallException;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.client.AiOperation;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.client.AnalogyText;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.config.AnalogyProperties;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.repository.AnalogyMemoRepository;
import com.example.capstone.analysis.repository.AnalogyRecommendationRepository;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.repository.AnalogyResultRepository.Pair;
import com.example.capstone.analysis.repository.AnalogyResultRepository.Slot;
import com.example.capstone.analysis.repository.NoteParagraphRepository;
import com.example.capstone.analysis.repository.NoteParagraphRepository.CandidateNote;
import com.example.capstone.analysis.repository.NoteParagraphRepository.Position;
import com.example.capstone.analysis.service.AnalogyCaller;
import com.example.capstone.analysis.service.AnalogyIndexService;
import com.example.capstone.analysis.service.AnalogyIndexService.Text;
import com.example.capstone.analysis.service.AnalogyRunService;
import com.example.capstone.analysis.service.AnalogyStop;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;

/**
 * 비슷한 개념 추천 흐름(docs #55, 계약 api/rules.md "비슷한 개념 추천"). 분석 작업이 기존 두 흐름(공유 키워드 경로, R1·R2 도출)의 결과를 게시하고
 * 완료된 뒤, 추천 전용 worker(AnalogyWorker)가 그 작업의 추천 실행을 선점해 부른다(docs #69). 검사를 통과한 카드는 AnalogyRunService.finish가 따로 게시한다.
 * <ol>
 * <li>요청 노트를 색인한다(바뀐 노트만 나누고, 글이 그대로인 문단은 임베딩을 다시 만들지 않는다). 추천 worker가 선점하기 전에 색인해 두므로(docs #85)
 * 보통은 할 일이 없고, 그 색인이 연속 실패 상한에 닿은 노트만 여기서 다시 시도한다.</li>
 * <li>질의 문단(앞의 queryLimit개)마다 가상 대응을 받아 그 글을 임베딩한다. 가상 대응 작성은 문단 임베딩과 함께 시작하고,
 * 임베딩 요청은 한 흐름에서 하나씩만 보낸다(문단 임베딩이 끝난 뒤 가상 대응 글 임베딩). 가상 대응이 낸 문단의 구조 요약은 설정과 상관없이 문단 단위로 보관한다(docs #90).</li>
 * <li>같은 사용자의, 최상위 주제가 다른 노트의 문단을 기준 순위와 가상 대응 순위의 RRF로 줄 세워 상위 50개를 고르기에 보낸다.
 * 후보 임베딩은 노트 묶음 단위로 나눠 읽고 질의마다 상위 몇 개만 남긴다(본문은 상위 후보만 읽는다). 후보 문단이 안전 상한을 넘으면 INPUT_LIMIT으로 멈춘다.
 * 후보 글은 원문의 앞 700자이고, rankSummary 설정이 켜져 있으면 구조 요약을 보관해 둔 후보는 요약을 보낸다.</li>
 * <li>질의마다 1위가 카드 후보다. 검색 유사도 순으로 대응을 쓰고 다른 모델이 검사한다. 순위 앞에서부터 3개씩 묶어 동시에 돌리고 결과는 순위 순서로 받는다.
 * 통과가 빈자리만큼 차거나 대응 작성을 6번 부르면 멈춘다.</li>
 * </ol>
 * 플래그는 실행을 선점할 때 본다(도는 중에 꺼져도 끝까지 돈다). 이 흐름의 어떤 실패도 던지지 않고 AI를 격리하지 않는다(AnalysisStageExecutor를 쓰지 않는다).
 * AI 호출 전마다(재전송 앞에서도) 흐름 마감, 실행의 lease, 결과가 낡았는지(그 노트의 더 새 작업의 성공, 분석한 뒤 요청 노트의 수정)를 확인한다.
 * 요청 노트가 고쳐졌으면 옛 본문으로 색인을 덮지 않는다. 단계 기록(analysis_stage)은 그 작업의 job_id에
 * 지금까지와 같은 stage_key("analogy:" + key)·operation·멱등 키로 남는다. 흐름 마감(flowLimit)은 돌기 시작할 때부터 세고, 임베딩 때문에 쓴 시간(임베딩 차례를
 * 기다린 시간과 임베딩 요청이 걸린 시간, docs #85)만큼 늦춘다. flowLimit은 LLM 단계(가상 대응, 고르기, 대응 작성, 검사)가 쓴다. 늦춰진 마감과 상관없이
 * 돌기 시작한 지 runLimit이 지나면 시간 초과로 끝낸다. 두 경우 모두 partial·TIMEOUT이다. AI 호출은 AiHttpClient의 뒤에서 도는 자리(전체-1)만 쓴다. 색인·단계 결과 보관·카드 게시는 따로 커밋한다.
 */
@Component
public class AnalogyFlow {
    private static final Logger log=LoggerFactory.getLogger(AnalogyFlow.class);
    /** 계약의 상한: 한 요청의 문단·질의, 질의마다 후보, 후보 글, 주제 이름, 다른 주제 수, 대응 작성 시도, 노트당 답 대기 카드. */
    static final int BATCH=8,TOP=50,PICK_TEXT=700,TOPIC=50,OTHER_TOPICS=30,ATTEMPTS=6,CARDS=AnalogyRecommendationRepository.CARD_LIMIT;
    /** 대응 작성을 한 묶음에서 동시에 돌리는 시도 수(보관한 결과를 쓰는 pick은 시도가 아니라 세지 않는다). */
    static final int CONCURRENT_ATTEMPTS=3;
    /** 후보 임베딩을 한 번에 읽는 문단 수(대략). 한 노트의 문단은 나누지 않는다. */
    static final int PAGE=512;
    /** 일반 분석이 도는 동안 임베딩 차례를 다시 보는 간격. */
    static final Duration HOLD=Duration.ofMillis(500);
    static final String UNASSIGNED="미분류";
    private final AnalogyProperties properties;
    private final AnalogyIndexService index;
    private final NoteParagraphRepository paragraphs;
    private final AnalogyMemoRepository memos;
    private final AnalogyRunService runs;
    private final AnalogyResultRepository results;
    private final AiHttpClient client;
    private final AiResponseValidator validator;
    private final AiPipelineConfiguration configuration;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;

    public AnalogyFlow(AnalogyProperties properties,AnalogyIndexService index,NoteParagraphRepository paragraphs,
            AnalogyMemoRepository memos,AnalogyRunService runs,AnalogyResultRepository results,AiHttpClient client,
            AiResponseValidator validator,AiPipelineConfiguration configuration,ObjectMapper mapper,TransactionTemplate transaction) {
        this.properties=properties;this.index=index;this.paragraphs=paragraphs;this.memos=memos;this.runs=runs;
        this.results=results;this.client=client;this.validator=validator;this.configuration=configuration;this.mapper=mapper;this.transaction=transaction;
    }

    /**
     * 선점한 실행 하나를 돌려 끝난 모양(DeveloperAnalogyRun)을 준다. cards는 검사를 통과하고 게시 직전 대조를 지난 카드다(게시는 부르는 쪽이 한다).
     * 실패를 던지지 않는다. 실행의 lease를 잃었거나 서버가 내려가 실행을 놓았으면 null이고, 그때는 아무것도 적지 않는다(다음 선점이 대기로 되돌려 이어 돈다).
     */
    public AnalogyRunService.Finished run(AnalogyRunService.Claimed claimed) {
        var run=new Run(claimed);
        run.execute();
        return claimed.lost()?null:run.outcome();
    }

    private record Para(UUID id,UUID noteId,int ordinal,List<String> headingPath,String text,String textSha256,String positionKey,
            int start,int end,float[] vector,UUID rootId,String topicName,String bodySha256) { }
    private static final class Hypothesis {
        final String key;final JsonNode value;final List<String> texts;volatile List<float[]> vectors;
        Hypothesis(String key,JsonNode value,List<String> texts) { this.key=key;this.value=value;this.texts=texts; }
        List<float[]> generated() { return vectors==null?List.of():vectors; }
    }
    /**
     * similarity는 후보 문단 id마다 검색 유사도다. summaries는 후보 문단 id마다 후보 글로 보낼 구조 요약이다(설정이 꺼져 있거나 보관한 요약이 없는 후보는 빠지고 원문을 보낸다).
     * 흐름 한 번에 한 번 읽은 같은 맵이라 순위 요청 본문과 순위 보관 키가 같은 요약을 본다.
     */
    private record Ranked(Para query,List<Para> candidates,String key,Map<UUID,Double> similarity,Map<UUID,String> summaries) { }
    private record CounterpartScore(UUID note,float similarity) { }
    private record Pick(Para query,Para candidate,double similarity) {
        CounterpartScore counterpartScore() { return new CounterpartScore(candidate.noteId(),(float)similarity); }
    }
    /** 카드 후보 하나의 준비: 다른 노트 본문, 보관 키와 그 보관 결과(없으면 state는 빈 문자열). */
    private record Draft(Pick pick,JsonNode other,String key,JsonNode memo,String state) {
        /** 대응 작성을 새로 부르는 pick인가(card가 attempts를 올리는 경우와 같다). */
        boolean attempt() { return !Set.of("none","fail","pass","mapped").contains(state); }
    }
    /** 한 pick의 결과: 카드(없으면 null) 또는 던진 예외. */
    private record Made(AnalogyCard card,RuntimeException failure) { }
    /** 노트의 주제 이름과 견줄 후보 노트들(total은 후보 문단 수). */
    private record Scope(String topicName,List<CandidateNote> notes,int total) { }
    private interface Sink { void accept(long key,float[] vector); }

    /** 추천 실행 하나의 흐름. 그 작업의 AI 호출 경로(AnalogyCaller)이기도 하다. */
    private final class Run implements AnalogyCaller {
        private final AnalogyRunService.Claimed claimed;
        private final Work job;
        private final Instant started=Instant.now();
        /**
         * 임베딩 구간(임베딩 차례를 기다린 시간과 임베딩 요청이 걸린 시간)의 기록. 구간이 열려 있는 동안 흐름 마감은 지금 시각만큼 늘 앞서가고, 닫히면 그 길이가 마감에 더해진다.
         * 가상 대응 작성(LLM)이 문단 임베딩과 겹쳐 도는 동안의 시간까지 빠지는 것은 받아들인다. 여러 스레드가 열고 닫으므로 monitor로 지키고, 겹친 구간은 한 번만 센다.
         */
        private final Object embeddingClock=new Object();
        private int embeddingOpen;
        private long embeddingSince,embeddingNanos;
        private final JsonNode note;
        private final List<AnalogyCard> cards=new ArrayList<>();
        private final AtomicLong input=new AtomicLong(),output=new AtomicLong();
        private final AtomicBoolean measured=new AtomicBoolean();
        private final Map<UUID,JsonNode> others=new ConcurrentHashMap<>();
        private final AtomicInteger attempts=new AtomicInteger();
        private String status,reason;
        private int queries,candidates;
        private Instant finished;

        Run(AnalogyRunService.Claimed claimed) {
            this.claimed=claimed;job=claimed.work();
            note=job.documents().stream().filter(doc->doc.path("noteId").asString().equals(job.noteId().toString())).findFirst().orElse(null);
        }
        AnalogyRunService.Finished outcome() {
            // 게시하는 트랜잭션이 카드의 두 노트를 다시 대조할 값: 흐름이 읽은 본문의 해시.
            var read=new HashMap<UUID,String>();
            if(note!=null) read.put(job.noteId(),AiResponseValidator.hash(note.path("body").asString()));
            others.forEach((id,doc)->{ if(doc!=null) read.put(id,AiResponseValidator.hash(doc.path("body").asString())); });
            return new AnalogyRunService.Finished(status,reason,queries,candidates,attempts.get(),cards,measured.get()?input.get():null,measured.get()?output.get():null,
                    started,finished,read);
        }
        void execute() {
            try {
                if(note==null || !index.ready()) { finish("skipped","AI_UNAVAILABLE");return; }
                int slots=CARDS-Math.max(0,results.openCardCount(job.userId(),job.noteId()));
                if(slots<=0) { finish("skipped","CARD_LIMIT");return; }
                flow(slots);
                if(status==null) { recheck();finish("completed",null); }
            } catch(AnalogyStop stop) { stopped(stop.reason()); }
            // 실행의 lease를 잃었거나 서버가 내려간다. 이 실행자는 아무것도 적지 않는다.
            catch(AnalogyRunService.LeaseLostException lost) { claimed.abandon(); }
            // 흐름 시간(흐름 마감, 실행 상한)이 다 돼 끊긴 호출은 HTTP 시간 제한이 먼저 걸리면 UNAVAILABLE로 온다. 이때 이유는 시간이다.
            catch(AiCallException failure) { stopped(failure.retryable() && exhausted()?"TIMEOUT":failure.reason().name()); }
            catch(RuntimeException failure) {
                // 노트·문단 글이나 AI 요청·응답이 메시지에 섞일 수 있어 예외의 종류만 남긴다.
                log.warn("비슷한 개념 추천 흐름이 내부 오류로 멈췄다: {} job={}",failure.getClass().getName(),job.id());
                stopped("INTERNAL");
            }
        }
        /**
         * 흐름의 시간이 다 된 것(흐름 마감, 실행 상한)과 그 노트의 더 새 작업이 성공한 것(SUPERSEDED)은 도중에 멈춘 것(partial)이고, 오류(흐름 시간이 남았는데 호출 하나가 시간 초과된 것 포함)는
         * 그때까지 카드가 있으면 partial, 없으면 failed다. SUPERSEDED면 카드를 모두 버린다.
         */
        private void stopped(String code) {
            if(AnalogyStop.SUPERSEDED.equals(code)) cards.clear();
            else recheck();
            boolean partial=AnalogyStop.SUPERSEDED.equals(code) || "TIMEOUT".equals(code) && exhausted() || !cards.isEmpty();
            finish(partial?"partial":"failed",code);
        }
        /** 시간이 다 됐거나(흐름 마감, 실행 상한) 곧 다 되는가. 흐름 마감이 늦춰졌어도 실행 상한은 그대로라 상한에 걸린 것도 참이다. */
        private boolean exhausted() { return !Instant.now().plusMillis(200).isBefore(deadline()); }
        /**
         * 지금 시각에서 본 마감: 흐름 마감(돌기 시작할 때부터 flowLimit에 임베딩에 쓴 시간을 더한 것)과 실행 상한(돌기 시작할 때부터 runLimit) 가운데 이른 것.
         * 읽을 때마다 다시 계산하므로(AiHttpClient도 볼 때마다 다시 읽는다) 임베딩 구간이 열려 있는 동안 흐름 마감은 계속 늦춰진다.
         */
        private Instant deadline() {
            long embedding;
            synchronized(embeddingClock) { embedding=embeddingOpen>0?embeddingNanos+System.nanoTime()-embeddingSince:embeddingNanos; }
            Instant flow=started.plus(properties.flowLimit()).plusNanos(embedding),cap=runDeadline();
            return flow.isBefore(cap)?flow:cap;
        }
        /** 실행 상한: 돌기 시작한 때부터 runLimit. 늦춰지지 않는다. */
        private Instant runDeadline() { return started.plus(properties.runLimit()); }
        private void openEmbedding() { synchronized(embeddingClock) { if(embeddingOpen++==0) embeddingSince=System.nanoTime(); } }
        private void closeEmbedding() { synchronized(embeddingClock) { if(--embeddingOpen==0) embeddingNanos+=System.nanoTime()-embeddingSince; } }
        /**
         * 게시 직전에 카드의 두 노트 본문이 흐름이 읽은 것과 같은지 다시 본다. 흐름이 도는 동안 바뀌었거나 지워진 노트의 카드는 낡은 근거 위치를
         * 가리키므로 뺀다(다음 분석이 보관한 대응을 지금 본문에서 다시 찾는다). 다시 보지 못하면 카드를 모두 뺀다.
         */
        private void recheck() {
            if(cards.isEmpty()) return;
            try {
                var read=new HashMap<UUID,String>();read.put(job.noteId(),AiResponseValidator.hash(note.path("body").asString()));
                others.forEach((id,doc)->{ if(doc!=null) read.put(id,AiResponseValidator.hash(doc.path("body").asString())); });
                var now=new HashMap<UUID,String>();
                for(AnalogyCard card:cards) for(UUID id:List.of(card.a().noteId(),card.b().noteId())) if(!now.containsKey(id)) {
                    JsonNode doc=read(()->paragraphs.note(job.userId(),id));
                    now.put(id,doc==null?"":AiResponseValidator.hash(doc.path("body").asString()));
                }
                cards.removeIf(card->!now.get(card.a().noteId()).equals(read.get(card.a().noteId())) || !now.get(card.b().noteId()).equals(read.get(card.b().noteId())));
            } catch(RuntimeException failure) {
                log.warn("비슷한 개념 카드의 노트를 다시 보지 못해 카드를 모두 뺐다: {} job={}",failure.getClass().getName(),job.id());
                cards.clear();
            }
        }
        private void finish(String status,String reason) { this.status=status;this.reason=reason;finished=Instant.now(); }

        private void flow(int slots) {
            UUID user=job.userId(),id=job.noteId();
            // 요청 노트가 그 사이 고쳐졌으면 옛 본문(스냅숏)으로 색인을 덮지 않고 멈춘다(분할 요청 앞의 확인과, 쓰기 직전의 본문 대조).
            if(!index.segmented(index.state(user,id),note.path("bodySha256").asString()) && !index.segment(this,user,note)) throw new AnalogyStop(AnalogyStop.SUPERSEDED);
            List<List<Text>> missing=index.missing(user,id);
            // 가상 대응 요청은 문단 글·주제 이름·다른 주제 목록만 쓰고 문단 임베딩은 쓰지 않는다(Para.vector는 rank에서만 쓴다). paragraphs()는 임베딩이 있는 문단만 주므로
            // 앞의 queryLimit개 문단 글은 outline으로 먼저 읽어, 가상 대응 작성을 문단 임베딩과 함께 시작한다. 흐름을 끝내는 조건(NO_CANDIDATES·INPUT_LIMIT)이 이미 정해지면
            // 가상 대응은 부르지 않고 문단 임베딩만 만든다(이 노트가 나중에 다른 노트의 후보가 된다).
            List<Para> outline=read(()->paragraphs.outline(user,id,properties.queries())).stream().map(row->para(row,null,null,UNASSIGNED,"")).toList();
            Scope early=outline.isEmpty()?null:scope(user,id);
            Map<UUID,Hypothesis> hypotheses=null;
            if(early!=null && early.total()>0 && early.total()<=properties.candidates()) {
                // 문단 임베딩이 끝났을 때만 질의·후보 수를 남긴다(예전에는 임베딩이 끝난 뒤에 정했다).
                List<Callable<Map<UUID,Hypothesis>>> both=List.of(
                        ()->{ embedMissing(missing);queries=outline.size();candidates=early.total();return null; },
                        ()->hypotheses(outline,early.topicName(),otherTopics(early.notes(),early.topicName())));
                hypotheses=all(both).get(1);
            } else embedMissing(missing);
            List<Para> own=read(()->paragraphs.paragraphs(user,id,properties.queries())).stream().map(row->para(row.fields(),row.vector(),null,UNASSIGNED,"")).toList();
            if(own.isEmpty()) { finish("skipped","NO_PARAGRAPHS");return; }
            Scope scope=early!=null?early:scope(user,id);
            List<CandidateNote> notes=scope.notes();String topicName=scope.topicName();int total=scope.total();
            if(total==0) { finish("skipped","NO_CANDIDATES");return; }
            queries=own.size();candidates=total;
            // 후보가 너무 많으면 순위 계산이 worker를 오래 붙잡는다. 가상 대응을 부르기 전에 흐름만 멈춘다.
            if(total>properties.candidates()) { stopped("INPUT_LIMIT");return; }
            // 임베딩 도중 문단이 다시 나뉘어 질의 문단이 달라졌으면 가상 대응을 지금 질의 기준으로 다시 받는다.
            if(hypotheses==null || !own.stream().map(Para::id).toList().equals(outline.stream().map(Para::id).toList())) hypotheses=hypotheses(own,topicName,otherTopics(notes,topicName));
            embedHypotheses(hypotheses);
            // 가상 대응이 failed인 문단도 질의다. 가상 대응 글이 없으므로 기준 순위만 쓴다(계약 4단계).
            List<List<AnalogyRanking.Scored>> tops=rank(own,hypotheses,notes);
            Map<Position,Para> found=candidates(tops,notes);
            // 순위에 든 후보 문단 전체의 구조 요약을 한 번에 읽는다. 설정이 꺼져 있으면 읽지 않고 모든 후보가 원문이다(docs #90).
            Map<UUID,String> summaries=properties.rankSummary()?summaries(found.values()):Map.of();
            var ranked=new ArrayList<Ranked>();
            for(int q=0;q<own.size();q++) {
                var top=new ArrayList<Para>();var similarity=new HashMap<UUID,Double>();
                for(var scored:tops.get(q)) {
                    Para candidate=found.get(position(notes,scored.key()));
                    if(candidate==null) continue;      // 순위를 센 뒤 지워진 노트
                    top.add(candidate);similarity.put(candidate.id(),scored.similarity());
                }
                ranked.add(new Ranked(own.get(q),top,rankingKey(own.get(q),topicName,top,summaries),similarity,summaries));
            }
            Map<UUID,Para> chosen=rankings(ranked,topicName);
            var picks=new ArrayList<Pick>();
            for(Ranked r:ranked) {
                Para candidate=chosen.get(r.query().id());
                if(candidate!=null) picks.add(new Pick(r.query(),candidate,r.similarity().get(candidate.id())));
            }
            var pairs=new HashMap<Pick,Pair>();
            var firstQuery=new HashMap<CounterpartScore,Integer>();
            for(Pick pick:picks) {
                pairs.put(pick,pair(pick));
                firstQuery.merge(pick.counterpartScore(),pick.query().ordinal(),Math::min);
            }
            // 유사도가 같은 질의끼리 비교한다. 노트 쌍 사이는 그 점수의 첫 질의 순이고, 같은 쌍 안은 주장 id 순이다.
            picks.sort(Comparator.comparingDouble((Pick p)->-(float)p.similarity())
                    .thenComparingInt(p->firstQuery.get(p.counterpartScore()))
                    .thenComparing(p->pairs.get(p).claim(user).toString()));
            // 같은 후보 문단을 골랐다면 앞의 질의만 쓴다.
            var usedParagraphs=new HashSet<UUID>();
            picks.removeIf(pick->!usedParagraphs.add(pick.candidate().id()));
            Map<Pair,Slot> available=read(()->results.available(user,id,picks.stream().map(pairs::get).toList()));
            var todo=picks.stream().filter(pick->available.containsKey(pairs.get(pick))).toList();
            // 같은 상대 노트는 한 묶음에서 한 번만 시도한다. 앞 후보가 통과하면 뒤의 문단 후보는 건너뛴다.
            var acceptedNotes=new HashSet<UUID>();
            // 순위 앞에서부터 묶음으로 돌린다. 묶음은 대응 작성을 새로 부르는 pick이 3개(남은 시도 수가 더 적으면 그만큼)가 되는 데서 끊고, 그 앞뒤의 보관한 결과를 쓰는 pick은
            // 같은 묶음에 든다. 묶음 안은 동시에 돌아도 pick마다 결과가 서로 독립이고(같은 글의 쌍은 앞 묶음에 보관된 뒤 읽도록 끊는다), 앞 묶음이 끝난 뒤에야 다음 묶음의
            // 상태(보관 결과·남은 시도)를 읽는다. 결과는 순위 순서로 받으며, 빈자리가 찬 뒤에는 대표 교체만 처리한다.
            // 시도는 묶음마다 남은 수 안이라 합계가 6을 넘지 않는다. 빈자리가 차서 버린 pick의 호출은 이미 나간 것이라 attempts에는 센다.
            int fresh=0,at=0;
            while(at<todo.size() && attempts.get()<ATTEMPTS) {
                var wave=new ArrayList<Draft>();var keys=new HashSet<String>();var waveNotes=new HashSet<UUID>();int room=Math.min(CONCURRENT_ATTEMPTS,ATTEMPTS-attempts.get()),needed=0;
                RuntimeException broken=null;
                Slot brokenSlot=null;
                for(;at<todo.size() && needed<room;at++) {
                    Pick pick=todo.get(at);UUID counterpart=pick.candidate().noteId();
                    Slot slot=available.get(pairs.get(pick));
                    if(acceptedNotes.contains(counterpart) || slot==Slot.ADD && fresh>=slots) continue;
                    if(waveNotes.contains(counterpart)) break;
                    Draft draft;
                    // 준비가 실패한 후보 앞까지 실행한다. 그 뒤에도 실패한 후보를 처리할 자리라면 예외를 던진다.
                    try { draft=draft(pick); } catch(RuntimeException failure) { broken=failure;brokenSlot=slot;break; }
                    if(draft==null) continue;        // 그 사이 바뀐 노트
                    if(!keys.add(draft.key())) break;
                    waveNotes.add(counterpart);
                    wave.add(draft);
                    if(draft.attempt()) needed++;
                }
                List<Made> made=made(wave);
                for(int i=0;i<wave.size();i++) {
                    Pick pick=wave.get(i).pick();
                    Slot slot=available.get(pairs.get(pick));
                    if(slot==Slot.ADD && fresh>=slots) continue;
                    RuntimeException failure=made.get(i).failure();
                    if(failure!=null) {
                        // 이 pick 앞의 카드는 남기고 뒤 순위의 결과는 넣지 않는다. 실패가 여럿이면 all()과 같이 lease 잃음 > 대체 > 그 밖(순위의 첫 실패) 순이다.
                        for(Made later:made.subList(i,made.size())) if(later.failure()!=null && AnalogyFlow.rank(later.failure())>AnalogyFlow.rank(failure)) failure=later.failure();
                        throw failure;
                    }
                    // 노트 쌍에 이미 표시되는 카드를 바꾸면 빈자리를 쓰지 않는다.
                    if(made.get(i).card()!=null) {
                        cards.add(made.get(i).card());
                        acceptedNotes.add(pick.candidate().noteId());
                        if(slot==Slot.ADD) fresh++;
                    }
                }
                if(broken!=null && (brokenSlot==Slot.REPLACE || fresh<slots)) throw broken;
            }
        }
        /** 노트의 최상위 주제 이름과 견줄 후보 노트. */
        private Scope scope(UUID user,UUID id) {
            JsonNode root=read(()->paragraphs.root(user,id));
            UUID rootId=root==null?null:UUID.fromString(root.path("id").asString());
            String topicName=root==null?UNASSIGNED:AnalogyText.cut(root.path("name").asString(),TOPIC);
            List<CandidateNote> notes=read(()->{
                List<CandidateNote> indexed=paragraphs.candidateNotes(user,id,rootId,properties.segmentProfile(),index.embeddingProfile());
                if(indexed.isEmpty()) return indexed;
                Set<UUID> full=results.fullCounterparts(user,id);
                return indexed.stream().filter(candidate->!full.contains(candidate.noteId())).toList();
            });
            return new Scope(topicName,notes,notes.stream().mapToInt(CandidateNote::paragraphs).sum());
        }
        private Pair pair(Pick pick) {
            return new Pair(side(job.noteId(),pick.query()),side(pick.candidate().noteId(),pick.candidate()),pick.similarity());
        }
        private AnalogyCard.Side side(UUID noteId,Para paragraph) {
            return new AnalogyCard.Side(noteId,0,paragraph.headingPath(),paragraph.positionKey(),paragraph.textSha256());
        }

        /**
         * 임베딩이 없는 문단을 묶음마다 하나씩 임베딩해 바로 저장한다. 추천용 임베딩 요청은 한 흐름에서 하나씩만 보낸다(AI 서버는 임베딩을 잠금 하나로 하나씩 계산해
         * 동시에 보내면 뒤 요청이 AI의 시간 제한에 걸려 다시 보내진다). 가상 대응 글의 임베딩도 이것이 끝난 뒤에 하나씩 보내므로 둘이 겹치지 않는다.
         */
        private void embedMissing(List<List<Text>> batches) {
            // 저장한 문단이 보낸 것보다 적으면 그 사이 노트가 다시 나뉘어 문단 id가 바뀐 것이다. 임베딩이 없는 문단을 다시 읽어 맞춘다(몇 번까지만).
            for(int round=0;round<3 && !batches.isEmpty();round++) {
                boolean drifted=false;
                for(var batch:batches) {
                    var vectors=index.embed(this,batch);
                    if(index.store(job.userId(),job.noteId(),vectors)<vectors.size()) { drifted=true;break; }
                }
                if(!drifted) return;
                batches=index.missing(job.userId(),job.noteId());
            }
        }

        /**
         * 질의마다 최종 순위 앞의 TOP개(AnalogyRanking.order와 같다). 후보 임베딩을 노트 묶음 단위로 나눠 읽으며 질의마다 상위 몇 개만 남기고,
         * 한쪽 상위에만 든 후보의 다른 쪽 순위를 세야 하면 한 번 더 읽는다. 읽는 사이마다 흐름 마감과 실행의 lease를 확인한다.
         */
        private List<List<AnalogyRanking.Scored>> rank(List<Para> queried,Map<UUID,Hypothesis> hypotheses,List<CandidateNote> notes) {
            var top=new AnalogyRanking.TopK(queried.stream().map(Para::vector).toList(),
                    queried.stream().map(q->hypotheses.containsKey(q.id())?hypotheses.get(q.id()).generated():List.<float[]>of()).toList(),TOP);
            scan(notes,top::add);
            if(top.secondPass()) scan(notes,top::recount);
            return top.result();
        }
        /** 후보 문단의 임베딩을 노트 순서대로 PAGE개 안팎씩 읽어 넘긴다. key는 후보 목록 안 순서(노트 순서, 노트 안 순번)다. */
        private void scan(List<CandidateNote> notes,Sink sink) {
            var at=new HashMap<UUID,Integer>();for(int i=0;i<notes.size();i++) at.put(notes.get(i).noteId(),i);
            var page=new ArrayList<UUID>();int size=0;
            for(int i=0;i<notes.size();i++) {
                page.add(notes.get(i).noteId());size+=notes.get(i).paragraphs();
                if(i+1<notes.size() && size+notes.get(i+1).paragraphs()<=PAGE) continue;
                guard();
                List<UUID> ids=List.copyOf(page);
                for(var vector:read(()->paragraphs.vectors(job.userId(),ids))) sink.accept(key(at.get(vector.noteId()),vector.ordinal()),vector.vector());
                page.clear();size=0;
            }
        }
        /** 순위에 든 후보 문단의 정보(본문 포함). 임베딩은 읽지 않는다. */
        private Map<Position,Para> candidates(List<List<AnalogyRanking.Scored>> tops,List<CandidateNote> notes) {
            var positions=new java.util.LinkedHashSet<Position>();
            for(var top:tops) for(var scored:top) positions.add(position(notes,scored.key()));
            var byNote=new HashMap<UUID,CandidateNote>();notes.forEach(note->byNote.put(note.noteId(),note));
            var out=new HashMap<Position,Para>();
            for(JsonNode row:read(()->paragraphs.details(job.userId(),positions))) {
                CandidateNote owner=byNote.get(UUID.fromString(row.path("noteId").asString()));
                Para para=para(row,null,owner.rootId(),owner.topicName(),owner.bodySha256());
                out.put(new Position(para.noteId(),para.ordinal()),para);
            }
            return out;
        }

        /** 다른 최상위 주제 가운데 후보 문단이 많은 30개(이름순으로 보낸다). 미분류와 이 노트의 주제는 넣지 않는다. */
        private List<String> otherTopics(List<CandidateNote> notes,String topicName) {
            var counts=new LinkedHashMap<String,Integer>();
            for(CandidateNote note:notes) if(note.rootId()!=null) counts.merge(AnalogyText.cut(note.topicName(),TOPIC),note.paragraphs(),Integer::sum);
            counts.remove(topicName);counts.remove(UNASSIGNED);
            return counts.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                    .limit(OTHER_TOPICS).map(Map.Entry::getKey).sorted().toList();
        }

        /**
         * 질의 문단마다 가상 대응(글의 임베딩은 embedHypotheses가 붙인다). 문단 글과 주제 이름 목록이 같으면 보관한 값을 쓴다. failed인 문단은 결과에 없다(기준 순위만 쓴다).
         * 가상 대응 결과를 얻을 때마다(보관한 값을 다시 쓸 때와 AI가 새로 답할 때 모두) 그 문단의 구조 요약을 문단 단위로 보관한다(docs #90). 고르기의 설정과 상관없이 보관한다.
         */
        private Map<UUID,Hypothesis> hypotheses(List<Para> own,String topicName,List<String> otherTopics) {
            Map<UUID,Hypothesis> out=new ConcurrentHashMap<>();var misses=new ArrayList<Para>();var remembered=new ArrayList<AnalogyMemoRepository.Summary>();
            for(Para query:own) {
                String key=key("hypothesis",properties.hypothesesProfile(),index.embeddingProfile(),query.headingPath(),query.text(),topicName,otherTopics);
                JsonNode memo=read(()->memos.find(job.userId(),"hypothesis",key));
                if(memo==null) { misses.add(query);continue; }
                var hypothesis=new Hypothesis(key,memo.path("value"),AnalogyIndexService.strings(memo.path("value").path("texts")));
                if(memo.path("vectors").isString()) hypothesis.vectors=AnalogyIndexService.decode(memo.path("vectors").asString());
                out.put(query.id(),hypothesis);
                summary(query,memo.path("value")).ifPresent(remembered::add);
            }
            keepSummaries(remembered);
            all(sized(misses,BATCH,batch->hypothesesRequest(batch,topicName,otherTopics)).stream().map(batch->(Callable<Void>)()->{
                ObjectNode request=hypothesesRequest(batch,topicName,otherTopics);
                JsonNode response=call("hypotheses:"+AiResponseValidator.hash(request.path("paragraphs").toString()),AiOperation.ANALOGY_HYPOTHESES,request,properties.hypothesesProfile());
                var fresh=new ArrayList<AnalogyMemoRepository.Summary>();
                for(var item:response.path("hypotheses")) {
                    if(!"generated".equals(item.path("status").asString())) continue;
                    Para query=batch.stream().filter(p->p.id().toString().equals(item.path("paragraphId").asString())).findFirst().orElseThrow();
                    var texts=new ArrayList<String>();
                    String summary=item.path("summary").asString().strip();if(!summary.isEmpty()) texts.add(summary);
                    for(var analog:item.path("analogs")) { String text=analog.path("text").asString().strip();if(!text.isEmpty()) texts.add(text); }
                    ObjectNode value=mapper.createObjectNode().put("status","generated");value.set("summary",item.path("summary"));value.set("analogs",item.path("analogs"));
                    value.set("texts",mapper.valueToTree(texts));
                    String key=key("hypothesis",properties.hypothesesProfile(),index.embeddingProfile(),query.headingPath(),query.text(),topicName,otherTopics);
                    write(()->memos.save(job.userId(),job.noteId(),null,"hypothesis",key,value,null));
                    out.put(query.id(),new Hypothesis(key,value,texts));
                    summary(query,item).ifPresent(fresh::add);
                }
                keepSummaries(fresh);
                return null;
            }).toList());
            return out;
        }
        /** 가상 대응 결과(보관한 값 또는 AI 응답의 항목) 하나에서 그 문단의 구조 요약. generated가 아니거나 요약이 비었으면 없다. */
        private java.util.Optional<AnalogyMemoRepository.Summary> summary(Para query,JsonNode hypothesis) {
            String text=hypothesis.path("summary").isString()?hypothesis.path("summary").asString().strip():"";
            if(!"generated".equals(hypothesis.path("status").asString()) || text.isEmpty()) return java.util.Optional.empty();
            return java.util.Optional.of(new AnalogyMemoRepository.Summary(query.noteId(),summaryKey(query),text));
        }
        /**
         * 구조 요약을 한 번에 보관한다. 실패해도 흐름은 이어 간다(그 문단은 고르기에 원문으로 들어갈 뿐이다). 쓰기는 write의 트랜잭션 밖에서 잡으므로
         * 그 트랜잭션은 이미 되돌려졌고 바깥 흐름은 트랜잭션 없이 돈다. lease를 잃었거나 흐름을 멈춰야 하는 예외는 삼키지 않는다.
         */
        private void keepSummaries(List<AnalogyMemoRepository.Summary> summaries) {
            if(summaries.isEmpty()) return;
            try { write(()->memos.saveSummaries(job.userId(),summaries)); }
            catch(AnalogyRunService.LeaseLostException|AnalogyStop stop) { throw stop; }
            // 요약 글이 메시지에 섞일 수 있어 예외의 종류만 남긴다.
            catch(RuntimeException failure) { log.warn("문단의 구조 요약을 보관하지 못했다: {} job={}",failure.getClass().getName(),job.id()); }
        }
        /** 순위에 든 후보 문단마다 보관한 구조 요약(없거나 빈 후보는 빠진다). 후보 전체를 한 번에 읽는다. 읽지 못하면 모든 후보가 원문이다. */
        private Map<UUID,String> summaries(java.util.Collection<Para> candidates) {
            var keys=new HashMap<UUID,String>();for(Para candidate:candidates) keys.put(candidate.id(),summaryKey(candidate));
            Map<String,String> stored;
            try { stored=read(()->memos.summaries(job.userId(),new HashSet<>(keys.values()))); }
            catch(AnalogyRunService.LeaseLostException|AnalogyStop stop) { throw stop; }
            catch(RuntimeException failure) { log.warn("문단의 구조 요약을 읽지 못해 후보 글을 모두 원문으로 보낸다: {} job={}",failure.getClass().getName(),job.id());return Map.of(); }
            var out=new HashMap<UUID,String>();
            keys.forEach((id,key)->{ String text=stored.get(key);if(text!=null && !text.isBlank()) out.put(id,text); });
            return Map.copyOf(out);
        }
        /** 문단의 구조 요약을 보관하는 키: 노트 id와 문단 색인의 글 해시. 문단 글이 바뀌면 옛 요약을 쓰지 않는다. */
        private String summaryKey(Para paragraph) { return key("summary",paragraph.noteId().toString(),paragraph.textSha256()); }
        /**
         * 가상 대응 글을 임베딩한다. 보관한 벡터가 있는 문단은 다시 부르지 않는다. 묶음마다 하나씩 보내고(문단 임베딩이 끝난 뒤에 부른다), 묶음이 끝날 때마다
         * 글이 다 찬 가상 대응부터 벡터를 보관해, 뒤의 묶음이 시간 초과·흐름 마감·재시작으로 끊겨도 다음 실행이 끝난 묶음을 다시 보내지 않는다.
         */
        private void embedHypotheses(Map<UUID,Hypothesis> out) {
            var texts=new ArrayList<Text>();var owners=new HashMap<String,Hypothesis>();var ids=new HashMap<Hypothesis,List<String>>();
            for(var hypothesis:out.values()) {
                if(hypothesis.vectors!=null || hypothesis.texts.isEmpty()) continue;
                var mine=new ArrayList<String>();
                for(String text:hypothesis.texts) { String id="g"+texts.size();texts.add(new Text(id,text));owners.put(id,hypothesis);mine.add(id); }
                ids.put(hypothesis,mine);
            }
            var embedded=new HashMap<String,float[]>();
            for(var batch:index.batches(texts)) {
                embedded.putAll(index.embed(this,batch));
                var touched=new java.util.LinkedHashSet<Hypothesis>();for(Text text:batch) touched.add(owners.get(text.id()));
                for(Hypothesis hypothesis:touched) keep(hypothesis,ids.get(hypothesis),embedded);
            }
        }
        /** 가상 대응 글이 모두 임베딩됐으면 벡터를 붙이고 보관한다. 글이 여러 묶음에 걸치면 마지막 묶음이 끝날 때 한 번 보관한다. */
        private void keep(Hypothesis hypothesis,List<String> ids,Map<String,float[]> embedded) {
            if(hypothesis.vectors!=null) return;
            var vectors=new ArrayList<float[]>();
            for(String id:ids) { float[] vector=embedded.get(id);if(vector==null) return;vectors.add(vector); }
            write(()->memos.save(job.userId(),job.noteId(),null,"hypothesis",hypothesis.key,hypothesis.value,AnalogyIndexService.encode(vectors)));
            hypothesis.vectors=List.copyOf(vectors);
        }
        private ObjectNode hypothesesRequest(List<Para> batch,String topicName,List<String> otherTopics) {
            ObjectNode request=mapper.createObjectNode();request.set("context",context());request.put("profileVersion",properties.hypothesesProfile());
            request.put("topicName",topicName);request.set("otherTopics",mapper.valueToTree(otherTopics));
            ArrayNode items=request.putArray("paragraphs");
            for(Para p:batch) { ObjectNode item=items.addObject().put("paragraphId",p.id().toString());item.set("headingPath",mapper.valueToTree(p.headingPath()));item.put("text",p.text()); }
            return request;
        }

        /** 질의마다 고르기 1위. 질의 문단 글과 후보 구성, 후보마다 보낸 글(원문 또는 요약)이 같으면 보관한 순서를 쓴다(후보는 행 id가 아니라 노트 id와 글 해시로 기억한다). */
        private Map<UUID,Para> rankings(List<Ranked> ranked,String topicName) {
            Map<UUID,Para> chosen=new ConcurrentHashMap<>();var misses=new ArrayList<Ranked>();
            for(Ranked r:ranked) {
                JsonNode memo=read(()->memos.find(job.userId(),"ranking",r.key()));
                if(memo==null) { misses.add(r);continue; }
                JsonNode first=memo.path("value").path("ranked").path(0);
                r.candidates().stream().filter(c->c.noteId().toString().equals(first.path(0).asString()) && c.textSha256().equals(first.path(1).asString()))
                        .findFirst().ifPresent(c->chosen.put(r.query().id(),c));
            }
            all(sized(misses,BATCH,batch->rankingsRequest(batch,topicName)).stream().map(batch->(Callable<Void>)()->{
                ObjectNode request=rankingsRequest(batch,topicName);
                JsonNode response=call("rank:"+AiResponseValidator.hash(request.path("queries").toString()),AiOperation.ANALOGY_RANKINGS,request,properties.rankProfile());
                for(var item:response.path("rankings")) {
                    if(!"ranked".equals(item.path("status").asString())) continue;
                    Ranked r=batch.stream().filter(b->b.query().id().toString().equals(item.path("paragraphId").asString())).findFirst().orElseThrow();
                    var byId=new HashMap<String,Para>();r.candidates().forEach(c->byId.put(c.id().toString(),c));
                    ArrayNode order=mapper.createArrayNode();
                    for(var id:item.path("ranked")) { Para c=byId.get(id.asString());order.addArray().add(c.noteId().toString()).add(c.textSha256()); }
                    ObjectNode value=mapper.createObjectNode().put("status","ranked");value.set("ranked",order);
                    write(()->memos.save(job.userId(),job.noteId(),null,"ranking",r.key(),value,null));
                    if(!item.path("ranked").isEmpty()) chosen.put(r.query().id(),byId.get(item.path("ranked").get(0).asString()));
                }
                return null;
            }).toList());
            return chosen;
        }
        /** 후보는 검색 순위가 드러나지 않게 candidateId 순으로 보낸다. 글은 원문의 앞 700자이고, 구조 요약을 실은 후보는 요약이다(같은 700자 상한). 질의 문단의 글은 언제나 원문이다. */
        private ObjectNode rankingsRequest(List<Ranked> batch,String topicName) {
            ObjectNode request=mapper.createObjectNode();request.set("context",context());request.put("profileVersion",properties.rankProfile());request.put("topicName",topicName);
            ArrayNode items=request.putArray("queries");
            for(Ranked r:batch) {
                ObjectNode query=items.addObject().put("paragraphId",r.query().id().toString());query.set("headingPath",mapper.valueToTree(r.query().headingPath()));query.put("text",r.query().text());
                ArrayNode list=query.putArray("candidates");
                for(Para c:r.candidates().stream().sorted(Comparator.comparing(c->c.id().toString())).toList()) {
                    ObjectNode candidate=list.addObject().put("candidateId",c.id().toString()).put("topicName",AnalogyText.cut(c.topicName(),TOPIC));
                    candidate.set("headingPath",mapper.valueToTree(c.headingPath()));candidate.put("text",AnalogyText.cut(r.summaries().getOrDefault(c.id(),c.text()),PICK_TEXT));
                }
            }
            return request;
        }
        /**
         * 고르기의 보관 키. 후보마다 노트 id, 글 해시, 주제 이름, 제목 경로이고, 구조 요약을 보낸 후보만 그 요약 글의 해시를 다섯 번째로 덧붙인다.
         * 요약을 보낸 후보가 없으면(설정이 꺼져 있을 때 포함) 요약을 쓰기 전과 같은 키라 이미 보관한 순위를 그대로 쓴다.
         */
        private String rankingKey(Para query,String topicName,List<Para> top,Map<UUID,String> summaries) {
            var identity=top.stream().map(c->{
                List<String> parts=List.of(c.noteId().toString(),c.textSha256(),AnalogyText.cut(c.topicName(),TOPIC),String.join("\u001f",c.headingPath()));
                String summary=summaries.get(c.id());
                if(summary==null) return parts;
                var withSummary=new ArrayList<>(parts);withSummary.add(AiResponseValidator.hash(summary));
                return withSummary;
            }).map(List::toString).sorted().toList();
            return key("ranking",properties.rankProfile(),query.headingPath(),query.text(),topicName,identity);
        }

        /** 카드 후보 하나를 준비한다(다른 노트와 보관한 결과를 읽는다). 그 사이 바뀐 노트이면 null이다. 이 흐름의 스레드에서만 부른다. */
        private Draft draft(Pick pick) {
            Para query=pick.query(),candidate=pick.candidate();
            JsonNode other=others.computeIfAbsent(candidate.noteId(),noteId->read(()->paragraphs.note(job.userId(),noteId)));
            if(other==null || !AiResponseValidator.hash(other.path("body").asString()).equals(candidate.bodySha256())) return null;
            String aBody=note.path("body").asString(),bBody=other.path("body").asString();
            String key=key("mapping",properties.mapProfile(),properties.verifyProfile(),query.headingPath(),aBody.substring(query.start(),query.end()),
                    candidate.headingPath(),bBody.substring(candidate.start(),candidate.end()));
            JsonNode memo=read(()->memos.find(job.userId(),"mapping",key));
            return new Draft(pick,other,key,memo,memo==null?"":memo.path("value").path("status").asString());
        }
        /** 묶음의 카드 후보를 동시에 돌리고 모두 끝날 때까지 기다린다. 결과는 입력 순서이고 실패한 후보는 던진 예외를 담는다. */
        private List<Made> made(List<Draft> wave) {
            var futures=wave.stream().map(draft->Concurrent.start(()->card(draft))).toList();var out=new ArrayList<Made>(wave.size());
            for(var future:futures) {
                try { out.add(new Made(Concurrent.join(future),null)); }
                catch(RuntimeException failure) { out.add(new Made(null,failure)); }
            }
            return out;
        }

        /**
         * 카드 후보 하나: 대응 작성과 검사. 두 문단의 글이 같으면 보관한 결과(통과·탈락·검사 전)를 쓰고 시도로 세지 않는다.
         * 검사에서 pass가 아닌 항목은 버리고, 남은 항목이 둘 이상이고 공통 발상과 다른 점이 모두 pass일 때만 카드다. 카드가 아니면 null이다.
         * 여러 후보가 동시에 부르므로 공유 상태는 attempts뿐이고, 카드는 돌려줄 뿐 cards에 넣지 않는다.
         */
        private AnalogyCard card(Draft draft) {
            Pick pick=draft.pick();Para query=pick.query(),candidate=pick.candidate();JsonNode other=draft.other(),memo=draft.memo();String key=draft.key(),state=draft.state();
            if(state.equals("none") || state.equals("fail")) return null;
            if(state.equals("pass")) return accept(query,candidate,other,pick.similarity(),absolute(memo.path("value").path("card"),query,candidate,other));
            ObjectNode card;JsonNode provenance;
            if(state.equals("mapped")) {
                card=absolute(memo.path("value").path("card"),query,candidate,other);provenance=memo.path("value").path("provenance");
                if(card==null) return null;
            } else {
                attempts.incrementAndGet();
                JsonNode response=call("map:"+key,AiOperation.ANALOGY_MAPPINGS,pairRequest(properties.mapProfile(),query,candidate,other),properties.mapProfile());
                if(!"card".equals(response.path("status").asString())) { remember(key,candidate,mapper.createObjectNode().put("status","none"));return null; }
                card=(ObjectNode)response.path("card").deepCopy();
                ObjectNode stamp=(ObjectNode)response.path("meta").deepCopy();stamp.remove("durationMs");provenance=mapper.createArrayNode().add(stamp);
                ObjectNode mapped=mapper.createObjectNode().put("status","mapped");mapped.set("card",relative(card,query,candidate));mapped.set("provenance",provenance);
                remember(key,candidate,mapped);
            }
            ObjectNode request=pairRequest(properties.verifyProfile(),query,candidate,other);request.set("card",card);request.set("generationProvenance",provenance);
            JsonNode verdict=call("verify:"+key,AiOperation.ANALOGY_VERIFICATIONS,request,properties.verifyProfile());
            var pass=new HashSet<String>();
            for(var item:verdict.path("itemVerdicts")) if("pass".equals(item.path("outcome").asString())) pass.add(item.path("itemRef").asString());
            ArrayNode kept=mapper.createArrayNode();for(var item:card.path("items")) if(pass.contains(item.path("itemRef").asString())) kept.add(item);
            if(kept.size()>=2 && "pass".equals(verdict.path("ideaVerdict").path("outcome").asString()) && "pass".equals(verdict.path("differenceVerdict").path("outcome").asString())) {
                card.set("items",kept);
                ObjectNode passed=mapper.createObjectNode().put("status","pass");passed.set("card",relative(card,query,candidate));
                remember(key,candidate,passed);
                return accept(query,candidate,other,pick.similarity(),card);
            }
            remember(key,candidate,mapper.createObjectNode().put("status","fail"));
            return null;
        }
        private void remember(String key,Para candidate,ObjectNode value) {
            write(()->memos.save(job.userId(),job.noteId(),candidate.noteId(),"mapping",key,value,null));
        }
        private ObjectNode pairRequest(String profile,Para query,Para candidate,JsonNode other) {
            ObjectNode request=mapper.createObjectNode();request.set("context",context());request.put("profileVersion",profile);
            request.putArray("documents").add(index.snapshot(note)).add(index.snapshot(other));
            request.set("a",side(note,query));request.set("b",side(other,candidate));
            return request;
        }
        private ObjectNode side(JsonNode doc,Para paragraph) {
            String body=doc.path("body").asString();
            ObjectNode side=mapper.createObjectNode().put("noteId",doc.path("noteId").asString()).put("noteVersion",doc.path("noteVersion").asInt())
                    .put("bodySha256",AiResponseValidator.hash(body));
            side.set("headingPath",mapper.valueToTree(paragraph.headingPath()));
            return side.put("startOffset",paragraph.start()).put("endOffset",paragraph.end()).put("quote",body.substring(paragraph.start(),paragraph.end()));
        }
        /** 근거 위치를 문단 시작에서 센 값으로 바꿔 보관한다. 노트의 다른 곳을 고쳐도 같은 문단이면 다시 쓸 수 있다. */
        private ObjectNode relative(ObjectNode card,Para query,Para candidate) {
            ObjectNode out=mapper.createObjectNode().put("idea",card.path("idea").asString()).put("difference",card.path("difference").asString());
            ArrayNode items=out.putArray("items");
            for(var item:card.path("items")) {
                ObjectNode copy=items.addObject().put("itemRef",item.path("itemRef").asString()).put("aItem",item.path("aItem").asString()).put("bItem",item.path("bItem").asString());
                for(String side:new String[]{"a","b"}) {
                    JsonNode evidence=item.path(side+"Evidence");int base=side.equals("a")?query.start():candidate.start();
                    copy.putObject(side).put("start",evidence.path("startOffset").asInt()-base).put("end",evidence.path("endOffset").asInt()-base).put("quote",evidence.path("quote").asString());
                }
            }
            return out;
        }
        /**
         * 보관한 카드의 근거를 지금 본문에서 다시 찾는다. 문단 시작에서 센 위치가 맞지 않으면 문단 안에서 저장 위치에 가장 가까운 같은 글을 쓴다
         * (받아들인 지식의 locate와 같은 방식). 찾지 못한 항목은 버리고, 둘 미만이면 null이다.
         */
        private ObjectNode absolute(JsonNode stored,Para query,Para candidate,JsonNode other) {
            ObjectNode card=mapper.createObjectNode().put("idea",stored.path("idea").asString());ArrayNode items=card.putArray("items");
            for(var item:stored.path("items")) {
                ObjectNode copy=mapper.createObjectNode().put("itemRef",item.path("itemRef").asString()).put("aItem",item.path("aItem").asString()).put("bItem",item.path("bItem").asString());
                boolean found=true;
                for(String side:new String[]{"a","b"}) {
                    JsonNode doc=side.equals("a")?note:other;Para paragraph=side.equals("a")?query:candidate;String body=doc.path("body").asString(),quote=item.path(side).path("quote").asString();
                    int at=locate(body,quote,paragraph,paragraph.start()+item.path(side).path("start").asInt());
                    if(at<0) { found=false;break; }
                    copy.putObject(side+"Evidence").put("noteId",doc.path("noteId").asString()).put("noteVersion",doc.path("noteVersion").asInt())
                            .put("bodySha256",AiResponseValidator.hash(body)).put("startOffset",at).put("endOffset",at+quote.length()).put("quote",quote);
                }
                if(found) items.add(copy);
            }
            card.put("difference",stored.path("difference").asString());
            return items.size()>=2?card:null;
        }
        private static int locate(String body,String quote,Para paragraph,int stored) {
            if(quote.isEmpty()) return -1;
            if(stored>=paragraph.start() && stored+quote.length()<=paragraph.end() && body.startsWith(quote,stored)) return stored;
            int best=-1;String region=body.substring(paragraph.start(),paragraph.end());
            for(int at=region.indexOf(quote);at>=0;at=region.indexOf(quote,at+1)) if(best<0 || Math.abs(paragraph.start()+at-stored)<Math.abs(best-stored)) best=paragraph.start()+at;
            return best;
        }
        private AnalogyCard accept(Para query,Para candidate,JsonNode other,double similarity,JsonNode card) {
            if(card==null) return null;
            var items=new ArrayList<AnalogyCard.Item>();
            for(var item:card.path("items")) {
                JsonNode a=item.path("aEvidence"),b=item.path("bEvidence");
                items.add(new AnalogyCard.Item(item.path("aItem").asString(),item.path("bItem").asString(),a.path("startOffset").asInt(),a.path("endOffset").asInt(),a.path("quote").asString(),
                        b.path("startOffset").asInt(),b.path("endOffset").asInt(),b.path("quote").asString()));
            }
            return new AnalogyCard(
                    new AnalogyCard.Side(job.noteId(),note.path("noteVersion").asInt(),query.headingPath(),query.positionKey(),query.textSha256()),
                    new AnalogyCard.Side(candidate.noteId(),other.path("noteVersion").asInt(),candidate.headingPath(),candidate.positionKey(),candidate.textSha256()),
                    card.path("idea").asString(),card.path("difference").asString(),similarity,items);
        }

        @Override public ObjectNode context() {
            ObjectNode context=mapper.createObjectNode();context.put("analysisJobId",job.id().toString());context.put("stageExecutionId",job.id().toString());
            context.put("userId",job.userId().toString());context.set("noteId",note.path("noteId"));context.set("noteVersion",note.path("noteVersion"));
            context.set("inputRevision",note.path("inputRevision"));context.put("graphRevision",job.graphRevision());context.put("pipelineVersion",AnalogyIndexService.PIPELINE_VERSION);
            return context;
        }
        /**
         * 그 작업의 단계 기록(stage_key "analogy:" + key)으로 멱등을 지키고, 보내기 전마다 흐름 마감·실행의 lease·그 노트의 더 새 작업의 성공을, 재전송 앞에서도
         * 마감과 reserveAttempt의 lease·더 새 작업·runtime을 확인한다. 재전송을 기다리기 전과 기다리는 동안에도 마감·lease를 본다.
         * 임베딩은 일반 분석이 도는 동안 새로 보내지 않고 차례를 기다린다({@link #awaitEmbeddingTurn}). 이미 나간 요청은 끝까지 간다.
         * meta가 맞지 않거나 422 UNSUPPORTED_PROFILE이어도 격리하지 않고 이 응답만 버린다.
         */
        @Override public JsonNode call(String key,AiOperation operation,ObjectNode request,String profile) {
            String stage="analogy:"+key;
            ((ObjectNode)request.path("context")).put("stageExecutionId",UUID.nameUUIDFromBytes((job.id()+":"+stage).getBytes(StandardCharsets.UTF_8)).toString());
            guard();
            if(runs.stale(claimed)) throw new AnalogyStop(AnalogyStop.SUPERSEDED);
            String hash=AiResponseValidator.hash(request.toString());
            JsonNode previous=runs.checkpoint(claimed,stage,hash);
            if(previous!=null) { validator.validate(operation,request,previous);meta(profile,previous);return previous; }
            boolean embedding=operation==AiOperation.EMBEDDINGS;
            AiHttpClient.CallResult result;
            // 임베딩은 차례를 기다린 시간과 요청이 걸린 시간이 흐름 마감에서 빠진다. 실패하거나 예외로 끝나도 그때까지 걸린 시간은 뺀다.
            if(embedding) openEmbedding();
            try {
                if(embedding) awaitEmbeddingTurn();
                try {
                    // 429·503의 Retry-After를 기다리기 전과 기다리는 동안에도 흐름 마감·lease를 본다(기존 분석의 호출은 그대로 기다린 뒤 재전송 앞에서만 본다).
                    // 임베딩의 재전송 앞에서는 일반 분석이 도는지 다시 보고 기다린다(첫 전송은 awaitEmbeddingTurn이 방금 보았다).
                    AtomicBoolean sent=new AtomicBoolean();
                    // 임베딩 요청이 걸린 시간은 흐름 마감에서 빠지므로(흐름 마감이 그동안 늦춰진다) 임베딩 호출은 실행 상한만 넘기지 않게 한다. AiHttpClient는 시도마다 남은 시간을
                    // 한 번 재서 요청 제한으로 쓰므로, 호출을 시작할 때의 흐름 마감을 넘기면 느린 임베딩이 늦춰지기 전의 마감에 끊긴다. guard()는 둘 다 본다.
                    result=client.call(operation,request,embedding?this::runDeadline:this::deadline,()->{
                        guard();
                        if(embedding && sent.getAndSet(true)) holdWhileAnalysisRuns();
                        runs.reserveAttempt(claimed,stage,operation.name(),request);
                    },this::guard,true);
                } finally { if(embedding) index.releaseEmbeddingTurn(); }
            } finally { if(embedding) closeEmbedding(); }
            meta(profile,result.body());
            runs.checkpoint(claimed,stage,operation.name(),request,result);
            JsonNode usage=result.body().path("usage");
            if(usage.isObject()) { input.addAndGet(usage.path("inputTokens").asLong());output.addAndGet(usage.path("outputTokens").asLong());measured.set(true); }
            return result.body();
        }
        /**
         * 임베딩 차례(이 서버의 추천용 임베딩 하나)를 얻는다. 일반 분석이 도는 동안(살아 있는 실행 중 분석 작업이 있는 동안)은 얻은 차례를 돌려주고 HOLD만큼 쉰다.
         * 차례를 기다린 시간은 임베딩 구간(call)에 들어 흐름 마감에서 빠진다. 기다리는 동안에도 lease와 마감을 본다. LLM 단계는 이 기다림과 상관없이 계속 돈다.
         */
        private void awaitEmbeddingTurn() {
            while(true) {
                guard();
                if(!index.embeddingTurn(HOLD.toMillis())) continue;
                boolean running;
                try { running=runs.analysisRunning(); } catch(RuntimeException failure) { index.releaseEmbeddingTurn();throw failure; }
                if(!running) return;
                index.releaseEmbeddingTurn();
                pause();
            }
        }
        /** 임베딩 차례를 쥔 채로(재전송 앞) 일반 분석이 끝나기를 기다린다. 쉬는 시간은 임베딩 구간 안이라 흐름 마감에서 빠지고, AiHttpClient는 마감을 볼 때마다 다시 읽는다. */
        private void holdWhileAnalysisRuns() {
            while(true) {
                guard();
                if(!runs.analysisRunning()) return;
                pause();
            }
        }
        /** HOLD만큼 쉰다(임베딩 구간 안에서만 부르므로 쉰 시간은 흐름 마감에서 빠진다). */
        private void pause() {
            try { Thread.sleep(HOLD.toMillis()); }
            catch(InterruptedException interrupted) { Thread.currentThread().interrupt();throw new AiCallException(AiCallException.Reason.UNAVAILABLE); }
        }
        private void guard() {
            if(claimed.lost()) throw new AnalogyRunService.LeaseLostException();
            if(!Instant.now().isBefore(deadline())) throw new AiCallException(AiCallException.Reason.TIMEOUT);
        }
        private void meta(String profile,JsonNode body) {
            if(!configuration.accepts(profile,body.path("meta"))) throw new AiCallException(AiCallException.Reason.PROFILE);
        }
    }

    private static Para para(JsonNode row,float[] vector,UUID rootId,String topicName,String bodySha256) {
        return new Para(UUID.fromString(row.path("id").asString()),UUID.fromString(row.path("noteId").asString()),row.path("ordinal").asInt(),
                AnalogyIndexService.strings(row.path("headingPath")),row.path("text").asString(),row.path("textSha256").asString(),row.path("positionKey").asString(),
                row.path("startOffset").asInt(),row.path("endOffset").asInt(),vector,rootId,topicName,bodySha256);
    }
    /** 후보 목록 안 순서: 노트 순서(노트 id 순)가 앞서고 같은 노트 안에서는 순번이다. */
    private static long key(int note,int ordinal) { return (long)note<<32|ordinal; }
    private static Position position(List<CandidateNote> notes,long key) { return new Position(notes.get((int)(key>>>32)).noteId(),(int)key); }
    /** 요청 본문(UTF-8)이 2 MiB를 넘지 않게 max개까지 묶는다. 하나만으로 넘으면 INPUT_LIMIT이다. */
    private <T> List<List<T>> sized(List<T> items,int max,Function<List<T>,ObjectNode> build) {
        var out=new ArrayList<List<T>>();int at=0;
        while(at<items.size()) {
            int n=Math.min(max,items.size()-at);
            while(n>0 && mapper.writeValueAsBytes(build.apply(items.subList(at,at+n))).length>AiHttpClient.REQUEST_LIMIT) n=n==1?0:n/2;
            if(n==0) throw new AiCallException(AiCallException.Reason.INPUT_LIMIT);
            out.add(List.copyOf(items.subList(at,at+n)));at+=n;
        }
        return out;
    }
    /** 동시에 보내고 모두 끝날 때까지 기다린다. 실패가 여럿이면 lease 잃음 > 대체 > 그 밖(입력 순서의 첫 실패) 순으로 하나를 던진다. */
    private static <T> List<T> all(List<Callable<T>> tasks) {
        var futures=tasks.stream().map(Concurrent::start).toList();var out=new ArrayList<T>(tasks.size());RuntimeException chosen=null;
        for(var future:futures) {
            try { out.add(Concurrent.join(future)); }
            catch(RuntimeException failure) { if(chosen==null || rank(failure)>rank(chosen)) chosen=failure; }
        }
        if(chosen!=null) throw chosen;
        return out;
    }
    private static int rank(RuntimeException failure) {
        if(failure instanceof AnalogyRunService.LeaseLostException) return 3;
        if(failure instanceof AnalogyStop stop && AnalogyStop.SUPERSEDED.equals(stop.reason())) return 2;
        return failure instanceof AnalogyStop?1:0;
    }
    private String key(Object... parts) {
        ArrayNode values=mapper.createArrayNode();for(Object part:parts) values.add(mapper.valueToTree(part));
        return AiResponseValidator.hash(values.toString());
    }
    private <T> T read(Supplier<T> query) { return transaction.execute(status->query.get()); }
    private void write(Runnable change) { transaction.executeWithoutResult(status->change.run()); }
}
