package com.example.capstone.analysis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.domain.AnalogyCard;
import com.example.capstone.analysis.repository.AnalogyResultRepository;
import com.example.capstone.analysis.service.AnalogyRunService;
import com.example.capstone.analysis.service.AnalysisWorkService;
import com.example.capstone.analysis.support.RankSummarySupport;
import com.example.capstone.analysis.support.SyntheticPipelineServer;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.analysis.worker.AnalogyWorker;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.user.domain.AppUser;
import com.example.capstone.user.domain.UserIdentity;
import com.example.capstone.support.ApiIntegrationSupport;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 비슷한 개념 추천 흐름(docs #55)을 실제 분석 worker·기존 두 흐름·추천 전용 worker·합성 AI로 돌린다. 카드 저장(AnalogyResultRepository)은 다른 작업이라 대역으로 받는다.
 * 분석 worker가 작업을 완료하면 추천 실행이 대기로 생기고(docs #69), 추천 worker가 그것을 돌린다. 앞 테스트의 노트는 색인된 것으로 표시해
 * 한가할 때 채우기가 이번 테스트의 노트만 고르게 하고, 앞 테스트가 남긴 대기·실행 중 추천 실행은 지운다.
 */
@SpringBootTest(properties={"capstone.ai.enabled=true","capstone.ai.pipeline.synthetic-stub=true","capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW",
        "capstone.ai.execution.worker-enabled=false","capstone.ai.execution.readiness-cache=0s","capstone.ai.analogy.readiness-cache=0s","capstone.ai.client.retry-base=0s",
        "capstone.developer.emails=dev@example.com","capstone.ai.analogy.candidate-limit=40","capstone.ai.analogy.heartbeat=1s"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
class AnalogyFlowIntegrationTest extends ApiIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final SyntheticPipelineServer server=new SyntheticPipelineServer();
    static final Path policy=policy();
    static Path policy() { try { Path path=Files.createTempFile("synthetic-policy-",".json");Files.writeString(path,SyntheticPipelineServer.POLICY);return path; } catch(Exception e) { throw new IllegalStateException(e); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) { p.add("capstone.ai.client.base-url",()->server.uri().toString());p.add("capstone.ai.client.service-token",()->SyntheticPipelineServer.TOKEN);p.add("capstone.ai.pipeline.policy-file",policy::toString); }
    @AfterAll static void cleanup() throws Exception { server.close();Files.delete(policy); }
    static final List<String> ANALOGY_PATHS=List.of("/analogy/paragraphs","/analogy/hypotheses","/analogy/rankings","/analogy/mappings","/verifications/analogies");
    static final String[] NEW_TABLES={"note_paragraph_index","note_paragraph","analogy_memo","analysis_analogy_run"};
    @Autowired AnalysisWorker worker;
    @Autowired AnalogyWorker analogyWorker;
    @Autowired AnalogyRunService runs;
    @Autowired com.example.capstone.analysis.worker.AnalogyFlow flow;
    @Autowired com.example.capstone.analysis.service.AiActivationService activation;
    @Autowired com.example.capstone.analysis.service.AnalogyIndexService analogyIndex;
    @Autowired com.example.capstone.analysis.config.AnalogyProperties analogyProperties;
    @Autowired AnalysisWorkService work;
    @Autowired AiPipelineConfiguration configuration;
    @Autowired EntityManager entityManager;
    @MockitoBean AnalogyResultRepository analogyResults;

    static void stubCardAvailability(AnalogyResultRepository analogyResults) {
        when(analogyResults.available(any(),any(),anyList())).thenAnswer(call->{
            List<AnalogyResultRepository.Pair> pairs=call.getArgument(2);
            var available=new java.util.HashMap<AnalogyResultRepository.Pair,AnalogyResultRepository.Slot>();
            for(var pair:pairs) available.put(pair,AnalogyResultRepository.Slot.ADD);
            return available;
        });
        when(analogyResults.selectForPublish(any(),anyList())).thenAnswer(call->call.getArgument(1));
    }

    @BeforeEach void reset() {
        server.mode="normal";server.readiness="ready";server.requests.clear();server.paths.clear();server.analogy.reset();server.analogyReady=true;
        jdbc.update("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running')");
        jdbc.update("update note set analysis_rerequested=false where analysis_rerequested");
        jdbc.update("delete from analysis_analogy_run where status in ('queued','running')");
        server.generalFailures.clear();
        jdbc.update("""
            insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status)
            select n.id,n.user_id,n.version,encode(sha256(convert_to(n.body,'UTF8')),'hex'),'analogy-segment-1','embeddings-bge-m3-1','ready' from note n
            on conflict(note_id) do update set note_version=excluded.note_version,body_sha256=excluded.body_sha256,status='ready',attempts=0
            """);
        flag(true,"all");
        stubCardAvailability(analogyResults);
    }

    @Test void disabledAccountMakesNoAnalogyCallsAndWritesNothingNew() throws Exception {
        flag(false,"developers");
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));note("B",topic("운영체제"),body("개요","독점","상한"));
        UUID job=submit(a);run(job);
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains),server.paths.toString());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:%'",Integer.class,job));
        assertFalse(analogyWorker.runOne(),"꺼진 계정의 작업에는 추천 실행이 생기지 않는다");
        assertFalse(worker.runOne(),"꺼진 계정의 노트는 한가할 때도 색인하지 않는다");
        for(String table:NEW_TABLES) assertEquals(0,count(table,userId),table);
        verifyNoInteractions(analogyResults);
        // 개발자 계정만 단계: 개발자가 아닌 계정은 꺼진 것과 같다.
        flag(true,"developers");server.paths.clear();
        job=submit(a);run(job);
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains),server.paths.toString());
        assertFalse(analogyWorker.runOne());assertFalse(worker.runOne());
        for(String table:NEW_TABLES) assertEquals(0,count(table,userId),table);
        verifyNoInteractions(analogyResults);
    }

    @Test void enabledAccountIndexesSearchesOtherTopicsPicksMapsVerifiesAndPublishesCards() throws Exception {
        UUID network=topic("네트워크"),os=topic("운영체제");
        UUID a=note("A",network,body("개요","독점","상한")),b=note("B",os,body("개요","독점","상한"));
        drainIdle();
        assertEquals("ready",jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,b));
        server.paths.clear();server.requests.clear();
        long revision=jdbc.queryForObject("select graph_revision from app_user where id=?",Long.class,userId);
        UUID job=submit(a);run(job);
        assertEquals(revision,jdbc.queryForObject("select graph_revision from app_user where id=?",Long.class,userId),"카드는 그래프 revision을 올리지 않는다");
        // 같은 상대 노트에서 두 문단을 골라도 대응 작성과 검사는 대표 후보 하나에만 보낸다.
        var sent=server.paths.stream().filter(p->ANALOGY_PATHS.contains(p) || p.equals("/embeddings")).toList();
        assertEquals(List.of("/analogy/hypotheses","/embeddings","/analogy/rankings"),sent.subList(0,3));
        assertEquals(List.of("/analogy/mappings","/verifications/analogies"),sent.subList(3,sent.size()));
        List<AnalogyCard> cards=published(job);assertEquals(1,cards.size());
        String aBody=body(a),bBody=body(b);
        for(AnalogyCard card:cards) {
            assertEquals(a,card.a().noteId());assertEquals(b,card.b().noteId());assertTrue(card.similarity()>0);
            assertEquals(card.a().positionKey(),jdbc.queryForObject("select position_key from note_paragraph where note_id=? and text_sha256=?",String.class,a,card.a().textSha256()));
            assertEquals(card.b().positionKey(),jdbc.queryForObject("select position_key from note_paragraph where note_id=? and text_sha256=?",String.class,b,card.b().textSha256()));
            assertTrue(card.a().positionKey().matches("\\[\".+ 절\"\\]#0#0"),card.a().positionKey());
            assertEquals(2,card.items().size());
            for(var item:card.items()) {
                assertEquals(item.aQuote(),aBody.substring(item.aStartOffset(),item.aEndOffset()));assertEquals(item.bQuote(),bBody.substring(item.bStartOffset(),item.bEndOffset()));
                assertFalse(item.aQuote().contains("\n") || item.bQuote().contains("\n"));
            }
        }
        var run=run(job,"status","reason","queries","candidates","attempts","cards");
        assertEquals(List.of("completed","null","2","2","1","1"),run);
        assertNotNull(jdbc.queryForObject("select input_tokens from analysis_analogy_run where job_id=?",Long.class,job));
        var operations=new HashSet<>(jdbc.queryForList("select operation from analysis_stage where job_id=? and stage_key like 'analogy:%'",String.class,job));
        assertEquals(Set.of("ANALOGY_HYPOTHESES","EMBEDDINGS","ANALOGY_RANKINGS","ANALOGY_MAPPINGS","ANALOGY_VERIFICATIONS"),operations);
        assertFalse(configuration.quarantined());
    }

    @Test void candidatesAreParagraphsOfOtherTopLevelTopicsAndUnassignedNotesOnlyMeetTopicNotes() throws Exception {
        UUID network=topic("네트워크"),os=topic("운영체제");
        UUID child=UUID.fromString(json(call("POST","/api/topics","{\"name\":\"이더넷\",\"parentId\":\""+network+"\"}").andExpect(status().isCreated())).path("id").asString());
        UUID a=note("A",network,body("개요","독점")),sameRoot=note("A2",child,body("개요","독점")),b=note("B",os,body("개요","독점"));
        UUID loose=note("U1",null,body("개요","독점")),looseOther=note("U2",null,body("개요","독점"));
        drainIdle();server.requests.clear();
        run(submit(a));
        assertEquals(paragraphs(b,loose,looseOther),rankedCandidates(),"같은 최상위 주제(하위 주제 포함)의 노트는 견주지 않는다");
        server.requests.clear();
        run(submit(loose));
        assertEquals(paragraphs(a,sameRoot,b),rankedCandidates(),"미분류끼리는 견주지 않는다");
    }

    @Test void anotherUsersParagraphsNeverEnterThisUsersRequests() throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));note("B",topic("운영체제"),body("개요","독점","상한"));
        UUID foreignTopic=UUID.fromString(json(call("POST","/api/topics","{\"name\":\"데이터베이스\"}",otherBearer).andExpect(status().isCreated())).path("id").asString());
        String foreignBody="다른 사용자\n\n## 독점 절\n\n타인 노트의 첫 문장은 독점 상황을 자기 말로 길게 적어 이 사용자의 글과 구분되게 만든다.\n"
                +"타인 노트의 둘째 문장도 독점 처리 방식을 자기 표현으로 길게 이어서 팔십 글자를 충분히 넘긴다.\n";
        UUID foreign=UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(Map.of("title","C","topicId",foreignTopic,"body",foreignBody)),otherBearer)
                .andExpect(status().isCreated())).path("id").asString());
        drainIdle();
        assertEquals("ready",jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,foreign));
        server.requests.clear();
        run(submit(a));
        Set<String> foreignIds=new HashSet<>(jdbc.queryForList("select id::text from note_paragraph where note_id=?",String.class,foreign));
        for(JsonNode request:server.requests) {
            if(!request.path("context").path("userId").asString().equals(userId.toString())) continue;
            String raw=request.toString();
            assertFalse(raw.contains(foreign.toString()) || raw.contains(foreignTopic.toString()),"다른 사용자의 노트 id");
            assertFalse(foreignIds.stream().anyMatch(raw::contains),"다른 사용자의 문단 id");
            assertFalse(raw.contains("타인 노트"),"다른 사용자의 본문");
        }
        assertFalse(rankedCandidates().isEmpty());
        assertTrue(rankedCandidates().stream().noneMatch(foreignIds::contains));
        assertEquals(0,jdbc.queryForObject("select count(*) from analogy_memo m join note n on n.id=m.note_id where m.user_id=? and n.user_id<>?",Integer.class,userId,userId));
    }

    @Test void stopsAtThreePassedCards() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점","경쟁");
        UUID job=submit(a);run(job);
        assertEquals(3,published(job).size());assertEquals(3,count("/analogy/mappings"));
        assertEquals(List.of("completed","3","3"),run(job,"status","attempts","cards"));
    }
    @Test void stopsAfterSixMappingAttempts() throws Exception {
        server.analogy.verdict="idea-fail";
        UUID a=pair("독점","상한","선점","경쟁","기록","복구","교체");
        UUID job=submit(a);run(job);
        assertEquals(6,count("/analogy/mappings"));assertEquals(6,count("/verifications/analogies"));
        verify(analogyResults,never()).publish(any(),any());
        assertEquals(List.of("completed","6","0"),run(job,"status","attempts","cards"));
    }
    @Test void skipsWhenTheNoteAlreadyHasThreeOpenCardsAndFillsOnlyTheFreeSlots() throws Exception {
        UUID a=distinctCounterparts("독점","상한");
        when(analogyResults.openCardCount(userId,a)).thenReturn(3);
        UUID job=submit(a);run(job);
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains));
        assertEquals(List.of("skipped","CARD_LIMIT","0"),run(job,"status","reason","cards"));
        when(analogyResults.openCardCount(userId,a)).thenReturn(2);
        job=submit(a);run(job);
        // 순위 앞의 후보 둘이 한 묶음으로 함께 돌아 대응 작성은 둘 부르지만, 빈자리 하나만큼 순위가 앞선 카드만 남는다.
        assertEquals(1,published(job).size());assertEquals(2,count("/analogy/mappings"));
    }

    @ParameterizedTest(name="{0} {1}")
    @CsvSource({
        "/analogy/paragraphs,503,failed,UNAVAILABLE","/analogy/paragraphs,422,failed,INVALID_RESPONSE","/analogy/paragraphs,garbage,failed,INVALID_RESPONSE",
        "/analogy/paragraphs,schema,failed,INVALID_RESPONSE","/analogy/paragraphs,invalid,failed,INVALID_RESPONSE","/analogy/paragraphs,profile422,failed,PROFILE",
        "/analogy/hypotheses,503,failed,UNAVAILABLE","/analogy/hypotheses,422,failed,INVALID_RESPONSE","/analogy/hypotheses,garbage,failed,INVALID_RESPONSE",
        "/analogy/hypotheses,schema,failed,INVALID_RESPONSE","/analogy/hypotheses,invalid,failed,INVALID_RESPONSE","/analogy/hypotheses,meta,failed,PROFILE",
        "/analogy/rankings,503,failed,UNAVAILABLE","/analogy/rankings,422,failed,INVALID_RESPONSE","/analogy/rankings,garbage,failed,INVALID_RESPONSE",
        "/analogy/rankings,schema,failed,INVALID_RESPONSE","/analogy/rankings,invalid,failed,INVALID_RESPONSE","/analogy/rankings,profile422,failed,PROFILE",
        "/analogy/mappings,503,failed,UNAVAILABLE","/analogy/mappings,422,failed,INVALID_RESPONSE","/analogy/mappings,garbage,failed,INVALID_RESPONSE",
        "/analogy/mappings,schema,failed,INVALID_RESPONSE","/analogy/mappings,invalid,failed,INVALID_RESPONSE","/analogy/mappings,meta,failed,PROFILE",
        "/verifications/analogies,503,failed,UNAVAILABLE","/verifications/analogies,422,failed,INVALID_RESPONSE","/verifications/analogies,garbage,failed,INVALID_RESPONSE",
        "/verifications/analogies,schema,failed,INVALID_RESPONSE","/verifications/analogies,invalid,failed,INVALID_RESPONSE","/verifications/analogies,profile422,failed,PROFILE",
        "/embeddings,503,failed,UNAVAILABLE","/embeddings,garbage,failed,INVALID_RESPONSE","/embeddings,meta,failed,PROFILE"})
    void anyAnalogyFailureKeepsTheJobAndItsExistingResultsWithoutQuarantine(String path,String failure,String state,String reason) throws Exception {
        note("B",topic("운영체제"),body("B>C","독점","상한"));drainIdle();
        UUID a=note("A",topic("네트워크"),body("A>B","독점","상한"));
        server.analogy.failures.put(path,failure);
        UUID job=submit(a);run(job);
        assertTrue(server.paths.contains(path));
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where job_id=? and kind='graph'",Integer.class,job),"기존 흐름의 결과가 게시된다");
        assertFalse(configuration.quarantined(),"AI 격리가 일어나지 않는다");
        verify(analogyResults,never()).publish(any(),any());
        assertEquals(List.of(state,reason,"0"),run(job,"status","reason","cards"));
        // 실패한 요청이 아닌 분석은 그대로 다음 작업에 쓸 수 있다.
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
    }

    @Test @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void cardStorageFailureRollsBackOnlyTheCardsAndPublishesTheExistingResults(org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        note("B",topic("운영체제"),body("B>C","독점","상한"));drainIdle();
        UUID a=note("A",topic("네트워크"),body("A>B","독점","상한"));
        doThrow(new IllegalStateException("card storage down")).when(analogyResults).publish(any(),any());
        UUID job=submit(a);run(job);
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where job_id=?",Integer.class,job));
        assertEquals(List.of("failed","INTERNAL","0"),run(job,"status","reason","cards"));
        // 로그에는 예외 종류와 작업 id만 남고 예외 메시지(본문·요청이 섞일 수 있다)는 남지 않는다.
        assertTrue(output.getOut().contains("java.lang.IllegalStateException job="+job),"카드 저장 실패의 종류와 작업 id를 남긴다");
        assertFalse(output.getOut().contains("card storage down"));
        // 저장소의 SQL이 실패해 Hibernate가 트랜잭션을 rollback-only로 표시해도 기존 결과는 게시된다.
        org.mockito.Mockito.reset(analogyResults);stubCardAvailability(analogyResults);
        doAnswer(invocation->{ entityManager.createNativeQuery("insert into analysis_analogy_run(job_id) values(null)").executeUpdate();return null; }).when(analogyResults).publish(any(),any());
        job=submit(a);run(job);
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where job_id=?",Integer.class,job));
        verify(analogyResults).publish(any(),any());
        assertEquals(List.of("failed","INTERNAL","0"),run(job,"status","reason","cards"));
    }

    @Test void skipsWithoutAnalogyProfilesAndNoLongerYieldsToAnotherWaitingJob() throws Exception {
        UUID a=pair("독점","상한");
        server.analogyReady=false;
        UUID job=submit(a);run(job);
        assertEquals(List.of("skipped","AI_UNAVAILABLE","0"),run(job,"status","reason","durationMs"));
        server.analogyReady=true;
        // 다른 사용자의 분석 작업이 기다려도 추천은 양보하지 않고 끝까지 돈다(docs #69). 작업 마감에 맞춘 건너뛰기(TIME_BUDGET)도 없다.
        job=submit(a);assertTrue(worker.runOne());
        UUID waiting=UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(Map.of("title","W","body","기다리는 노트")),otherBearer).andExpect(status().isCreated())).path("id").asString());
        UUID other=UUID.fromString(json(call("POST","/api/notes/"+waiting+"/analysis",null,otherBearer).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("completed","null","1"),run(job,"status","reason","cards"));
        assertEquals("pending",jdbc.queryForObject("select status from analysis_job where id=?",String.class,other),"기다리던 작업은 그대로 기다린다");
        run(other);
    }

    @Test void aRetryIsSentEvenWhileAnotherAnalysisWaits() throws Exception {
        UUID a=pair("독점","상한");
        UUID waiting=note("W",null,"기다리는 노트");
        server.analogy.failures.put("/analogy/rankings#1","503");
        server.analogy.onCall=(path,count)->{ if(path.equals("/analogy/rankings")) jdbc.update("update note set analysis_rerequested=true where id=?",waiting); };
        UUID job=submit(a);run(job);
        assertEquals(2,count("/analogy/rankings"),"503 뒤 양보하지 않고 다시 보낸다");
        assertEquals(List.of("completed","null","1"),run(job,"status","reason","cards"));
        assertEquals(2,jdbc.queryForObject("select attempts from analysis_stage where job_id=? and operation='ANALOGY_RANKINGS'",Integer.class,job));
    }

    // ---- 낡은 결과 버리기: 그 노트의 더 새 분석 작업이 성공해 일반 결과를 게시하면 앞 실행의 카드는 게시하지 않는다

    @Test void aNewerAnalysisCompletingWhileTheRunIsGoingStopsItAndDiscardsItsCards() throws Exception {
        UUID a=pair("독점","상한");
        UUID[] newer={null};
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/analogy/mappings") || count!=1) return;
            try {
                call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body",body("개요","독점","상한","선점"),"version",0))).andExpect(status().isOk());
                newer[0]=submit(a);assertTrue(worker.runOne());
                assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,newer[0]));
            } catch(Exception e) { throw new IllegalStateException(e); }
        };
        // 순위 앞의 후보 둘이 한 묶음으로 함께 나가므로 둘째 요청은 이미 나갔을 수 있다. 응답이 늦게 와 검사 앞에서 더 새 작업의 성공을 본다.
        server.analogy.failures.put("/analogy/mappings","sleep:500");
        UUID job=submit(a);assertTrue(worker.runOne());
        assertEquals("queued",jdbc.queryForObject("select status from analysis_analogy_run where job_id=?",String.class,job));
        assertTrue(analogyWorker.runOne());
        assertTrue(count("/analogy/mappings")<=2);assertEquals(0,count("/verifications/analogies"));
        verify(analogyResults,never()).publish(argThat(w->w.id().equals(job)),any());
        assertEquals(List.of("partial","SUPERSEDED","0"),run(job,"status","reason","cards"));
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job),"앞 작업의 상태는 그대로다");
        // 카드는 새 작업의 실행이 보관해 둔 결과로 다시 찾는다.
        assertEquals("queued",jdbc.queryForObject("select status from analysis_analogy_run where job_id=?",String.class,newer[0]));
        // 고친 노트는 추천 worker가 다시 색인한 뒤에 선점한다.
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
        assertEquals("completed",run(newer[0],"status").getFirst());
        assertFalse(published(newer[0]).isEmpty());
    }
    @Test void aNewerAnalysisCompletingAfterTheLastCallStillDiscardsTheCardsAtPublish() throws Exception {
        UUID a=pair("독점");
        // 마지막 AI 호출(검사)이 나간 뒤에 더 새 작업이 성공한다. 흐름은 더 부를 것이 없어 끝나고, 게시하는 트랜잭션이 그것을 보고 버린다.
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/verifications/analogies")) return;
            try { UUID newer=submit(a);assertTrue(worker.runOne());assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,newer)); }
            catch(Exception e) { throw new IllegalStateException(e); }
        };
        UUID job=submit(a);assertTrue(worker.runOne());assertTrue(analogyWorker.runOne());
        assertEquals(1,count("/verifications/analogies"));
        verify(analogyResults,never()).publish(argThat(w->w.id().equals(job)),any());
        assertEquals(List.of("partial","SUPERSEDED","0","1"),run(job,"status","reason","cards","attempts"));
    }
    @Test void aNewerAnalysisThatIsOnlyAcceptedOrFailsDoesNotDiscardTheCards() throws Exception {
        UUID a=pair("독점","상한");
        // 새 작업이 접수만 된 채로 흐름이 끝난다.
        UUID[] newer={null};
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/analogy/mappings") || count!=1) return;
            try { newer[0]=submit(a); } catch(Exception e) { throw new IllegalStateException(e); }
        };
        UUID job=submit(a);assertTrue(worker.runOne());assertTrue(analogyWorker.runOne());
        assertEquals(List.of("completed","1"),run(job,"status","cards"));assertEquals(1,published(job).size());
        assertEquals("pending",jdbc.queryForObject("select status from analysis_job where id=?",String.class,newer[0]));
        // 새 작업이 실패해도 그렇다. 접수만 된 작업은 실패로 끝내 두고, 보관한 대응 결과를 지워 대응 작성을 다시 부르게 한다.
        var accepted=work.claim();assertEquals(newer[0],accepted.id());work.fail(accepted,"UNAVAILABLE");
        jdbc.update("delete from analogy_memo where user_id=? and stage='mapping'",userId);
        clearInvocations(analogyResults);
        var once=new java.util.concurrent.atomic.AtomicBoolean();UUID[] failed={null};
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/analogy/mappings") || !once.compareAndSet(false,true)) return;
            try { failed[0]=submit(a);var claimed=work.claim();assertEquals(failed[0],claimed.id());work.fail(claimed,"UNAVAILABLE"); }
            catch(Exception e) { throw new IllegalStateException(e); }
        };
        UUID later=submit(a);assertTrue(worker.runOne());assertTrue(analogyWorker.runOne());
        assertEquals("failed",jdbc.queryForObject("select status from analysis_job where id=?",String.class,failed[0]));
        assertEquals(List.of("completed","1"),run(later,"status","cards"));assertEquals(1,published(later).size());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_analogy_run where job_id=?",Integer.class,failed[0]),"실패한 작업에는 추천 실행이 없다");
    }
    @Test void onlyTheNewestQueuedRunOfANoteIsKept() throws Exception {
        UUID a=pair("독점","상한");
        UUID first=submit(a);assertTrue(worker.runOne());
        UUID second=submit(a);assertTrue(worker.runOne());
        assertEquals(List.of("skipped","SUPERSEDED"),run(first,"status","reason"),"더 새 작업이 완료되는 트랜잭션이 앞 작업의 대기 실행을 닫는다");
        assertEquals("queued",run(second,"status").getFirst());
        assertTrue(analogyWorker.runOne());assertFalse(analogyWorker.runOne());
        assertEquals("completed",run(second,"status").getFirst());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:%'",Integer.class,first),"닫은 실행은 AI를 부르지 않는다");
        verify(analogyResults,never()).publish(argThat(w->w.id().equals(first)),any());
    }

    // ---- 살아 있다는 표시와 복구

    @Test void aRunWhoseLeaseLapsedGoesBackToTheQueueAndResumesWithoutRecallingFinishedStages() throws Exception {
        UUID a=pair("독점","상한");
        server.analogy.blockPath="/analogy/mappings";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        UUID job=submit(a);assertTrue(worker.runOne());
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS));
            // 서버가 멈춘 것처럼 살아 있다는 표시를 끊는다. 돌던 실행자는 응답을 받은 뒤 단계 기록을 남기지 못하고 아무것도 적지 않은 채 놓는다.
            jdbc.update("update analysis_analogy_run set lease_until=clock_timestamp()-interval '1 second' where job_id=?",job);
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
        } finally { server.analogy.release.countDown(); }
        assertEquals(List.of("running","0"),run(job,"status","requeues"));
        verify(analogyResults,never()).publish(any(),any());
        server.analogy.blockPath=null;
        assertTrue(analogyWorker.runOne(),"다음 선점이 끊긴 실행을 대기로 되돌려 이어 돈다");
        assertEquals(List.of("completed","1","1"),run(job,"status","requeues","cards"));
        assertEquals(1,published(job).size());
        // 끝난 단계(가상 대응, 그 글의 임베딩, 고르기)는 보관한 결과를 써 AI를 다시 부르지 않는다. 응답을 남기지 못한 대응 작성만 다시 부른다.
        assertEquals(1,count("/analogy/hypotheses"));assertEquals(1,count("/analogy/rankings"));assertEquals(1,embeddings());
        assertEquals(2,count("/analogy/mappings"));assertEquals(1,count("/verifications/analogies"));
        assertEquals(List.of(2),jdbc.queryForList("select attempts from analysis_stage where job_id=? and operation='ANALOGY_MAPPINGS' order by stage_key",Integer.class,job),
                "단계 기록은 같은 작업·같은 키에 시도를 하나 더 올린다");
    }
    @Test void aRunRequeuedBeyondTheLimitFailsWithInternal() throws Exception {
        UUID a=pair("독점");
        UUID job=submit(a);assertTrue(worker.runOne());
        var claimed=runs.claim();assertEquals(job,claimed.jobId());
        jdbc.update("update analysis_analogy_run set requeues=3,lease_until=clock_timestamp()-interval '1 second' where job_id=?",job);
        assertFalse(analogyWorker.runOne());
        assertEquals(List.of("failed","INTERNAL","0","3"),run(job,"status","reason","cards","requeues"));
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains),server.paths.toString());
    }
    @Test void anExecutorThatLostItsLeaseCannotPublish() throws Exception {
        UUID a=pair("독점");
        UUID job=submit(a);assertTrue(worker.runOne());
        var stale=runs.claim();assertEquals(job,stale.jobId());
        jdbc.update("update analysis_analogy_run set lease_until=clock_timestamp()-interval '1 second' where job_id=?",job);
        var fresh=runs.claim();assertEquals(job,fresh.jobId());assertNotEquals(stale.token(),fresh.token());
        assertEquals(List.of("running","1"),run(job,"status","requeues"));
        var card=new AnalogyCard(new AnalogyCard.Side(a,0,List.of("가"),"k",AiResponseValidator.hash("a")),new AnalogyCard.Side(UUID.randomUUID(),0,List.of("나"),"k",AiResponseValidator.hash("b")),
                "공통 발상","다른 점",0.9,List.of(new AnalogyCard.Item("가","나",0,1,"가",0,1,"나")));
        var done=new AnalogyRunService.Finished("completed",null,1,1,1,List.of(card),null,null,Instant.now(),Instant.now(),Map.of());
        assertThrows(AnalogyRunService.LeaseLostException.class,()->runs.finish(stale,done));
        assertFalse(runs.heartbeat(stale),"표시를 잃은 실행자는 표시를 늘리지도 못한다");
        verify(analogyResults,never()).publish(any(),any());
        assertEquals(fresh.token(),jdbc.queryForObject("select lease_token from analysis_analogy_run where job_id=?",UUID.class,job));
        runs.finish(fresh,new AnalogyRunService.Finished("skipped","NO_PARAGRAPHS",0,0,0,List.of(),null,null,Instant.now(),Instant.now(),Map.of()));
        assertEquals(List.of("skipped","NO_PARAGRAPHS"),run(job,"status","reason"));
    }

    // ---- 분석이 끝난 뒤(다시 분석하지 않고) 요청 노트를 고친 경우

    @Test void aRequestNoteEditedBeforeTheRunStartsIsNotRunAndItsNewIndexIsNotOverwritten() throws Exception {
        UUID a=pair("독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body",body("개요","독점","상한","선점"),"version",0))).andExpect(status().isOk());
        assertFalse(worker.runOne(),"대기 중인 추천 실행의 요청 노트는 한가할 때 채우기가 고르지 않는다");
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("skipped","SUPERSEDED","0"),run(job,"status","reason","cards"));
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains),server.paths.toString());
        verify(analogyResults,never()).publish(any(),any());
        // 실행이 닫힌 뒤 한가할 때 채우기가 지금 본문으로 색인한다.
        drainIdle();
        assertEquals(AiResponseValidator.hash(body(a)),jdbc.queryForObject("select body_sha256 from note_paragraph_index where note_id=?",String.class,a));
    }
    @Test void aRequestNoteEditedWhileItIsBeingSegmentedLeavesTheOldBodyUnindexedAndPublishesNothing() throws Exception {
        note("B",topic("운영체제"),body("개요","독점","상한"));drainIdle();
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));
        String old=body(a);
        UUID job=submit(a);assertTrue(worker.runOne());
        // 실행 앞 색인이 나누는 사이 노트를 고친다. 옛 본문으로 색인을 덮지 않고, 다음 차례가 그 대기 실행을 닫는다.
        server.analogy.blockPath="/analogy/paragraphs";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS));
            call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body",body("개요","독점","상한","선점"),"version",0))).andExpect(status().isOk());
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
        } finally { server.analogy.release.countDown(); }
        // 같은 차례의 다음 걸음 앞에서 닫기 규칙이 그 대기 실행을 닫는다.
        assertEquals(List.of("skipped","SUPERSEDED","0"),run(job,"status","reason","cards"));
        assertEquals(0,jdbc.queryForObject("select count(*) from note_paragraph_index where note_id=? and body_sha256=?",Integer.class,a,AiResponseValidator.hash(old)),
                "옛 본문으로 색인을 덮지 않는다");
        assertEquals(0,count("/analogy/hypotheses"));
        verify(analogyResults,never()).publish(any(),any());
    }
    @Test void thePublishingTransactionDropsCardsWhoseNotesChangedAfterTheFlowReadThem() throws Exception {
        UUID a=pair("독점");
        UUID b=jdbc.queryForObject("select id from note where user_id=? and title='B' order by created_at desc limit 1",UUID.class,userId);
        UUID job=submit(a);assertTrue(worker.runOne());
        var claimed=runs.claim();assertEquals(job,claimed.jobId());
        Map<UUID,String> read=Map.of(a,AiResponseValidator.hash(body(a)),b,AiResponseValidator.hash(body(b)));
        // 흐름이 대조를 마친 뒤 게시 전에 상대 노트가 고쳐졌다. 그 카드는 빠지고 실행은 끝난 모양 그대로다.
        call("PUT","/api/notes/"+b,mapper.writeValueAsString(Map.of("title","B","body",body(b)+"덧붙인 줄\n","version",0))).andExpect(status().isOk());
        var card=new AnalogyCard(new AnalogyCard.Side(a,0,List.of("독점 절"),"k",AiResponseValidator.hash("a")),new AnalogyCard.Side(b,0,List.of("독점 절"),"k",AiResponseValidator.hash("b")),
                "공통 발상","다른 점",0.9,List.of(new AnalogyCard.Item("가","나",0,1,"가",0,1,"나")));
        runs.finish(claimed,new AnalogyRunService.Finished("completed",null,1,1,1,List.of(card),null,null,Instant.now(),Instant.now(),read));
        assertEquals(List.of("completed","0"),run(job,"status","cards"));
        // 요청 노트가 고쳐졌으면 실행 전체가 낡은 것이다.
        UUID second=submit(a);assertTrue(worker.runOne());
        claimed=runs.claim();assertEquals(second,claimed.jobId());
        read=Map.of(a,AiResponseValidator.hash(body(a)),b,AiResponseValidator.hash(body(b)));
        int version=jdbc.queryForObject("select version from note where id=?",Integer.class,a);
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body",body(a)+"덧붙인 줄\n","version",version))).andExpect(status().isOk());
        runs.finish(claimed,new AnalogyRunService.Finished("completed",null,1,1,1,List.of(card),null,null,Instant.now(),Instant.now(),read));
        assertEquals(List.of("partial","SUPERSEDED","0"),run(second,"status","reason","cards"));
        verify(analogyResults,never()).publish(any(),any());
    }

    // ---- 한가할 때 채우기와의 관계, AI 준비, 꺼진 동안, 종료, 임베딩 재전송

    @Test void idleFillDoesNotTouchTheNoteARunIsIndexing() throws Exception {
        note("B",topic("운영체제"),body("개요","독점","상한"));drainIdle();
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));
        UUID job=submit(a);assertTrue(worker.runOne());server.paths.clear();
        server.analogy.blockPath="/analogy/paragraphs";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS));
            assertFalse(worker.runOne(),"추천 worker가 실행 앞에 색인하는 노트는 한가할 때 채우기가 고르지 않는다");
            assertEquals(1,count("/analogy/paragraphs"));
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
        } finally { server.analogy.release.countDown(); }
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
        assertEquals(1,count("/analogy/paragraphs"));
        assertEquals(List.of("completed","1"),run(job,"status","cards"));
        assertEquals("ready",jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,a));
    }
    @Test void whileTheAiIsNotReadyTheQueueIsKeptAndRunsWhenItIsBack() throws Exception {
        UUID a=pair("독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        server.readiness="unavailable";
        assertFalse(analogyWorker.runOne());assertFalse(analogyWorker.runOne());
        assertEquals("queued",run(job,"status").getFirst());
        server.readiness="ready";
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("completed","1"),run(job,"status","cards"));
    }
    @Test void whileTheAiIsOffQueuedAndLapsedRunsAreClosedButALiveOneIsLeft() throws Exception {
        UUID a=pair("독점");
        UUID lapsed=submit(a);assertTrue(worker.runOne());
        assertEquals(lapsed,runs.claim().jobId());
        jdbc.update("update analysis_analogy_run set lease_until=clock_timestamp()-interval '1 second' where job_id=?",lapsed);
        UUID live=note("L",topic("보안"),body("개요","독점"));drainIdle();
        UUID liveJob=submit(live);assertTrue(worker.runOne());
        jdbc.update("update analysis_analogy_run set status='running',started_at=clock_timestamp(),lease_token=gen_random_uuid(),lease_until=clock_timestamp()+interval '60 seconds' where job_id=?",liveJob);
        UUID queued=note("Q",topic("보안2"),body("개요","상한"));drainIdle();
        UUID queuedJob=submit(queued);assertTrue(worker.runOne());
        assertEquals(2,runs.skipQueued());
        assertEquals(List.of("skipped","AI_UNAVAILABLE"),run(lapsed,"status","reason"));
        assertEquals(List.of("skipped","AI_UNAVAILABLE","0"),run(queuedJob,"status","reason","durationMs"));
        assertEquals("running",run(liveJob,"status").getFirst(),"표시가 살아 있는 실행은 그 실행자가 닫는다");
    }
    @Test void onShutdownTheStoppedRunGoesBackToTheQueueWithoutCountingARequeue() throws Exception {
        UUID a=pair("독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        var stopping=new AnalogyWorker(runs,flow,activation,analogyIndex,analogyProperties);
        server.analogy.blockPath="/analogy/mappings";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(stopping::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS));
            var close=AnalogyWorker.class.getDeclaredMethod("close");close.setAccessible(true);
            var closing=executor.submit(()->{ close.invoke(stopping);return null; });
            // 흐름은 붙잡힌 응답을 받은 뒤 다음 확인에서 멈춘다.
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));closing.get(30,TimeUnit.SECONDS);
        } finally { server.analogy.release.countDown(); }
        assertEquals(List.of("queued","0","null"),run(job,"status","requeues","lease_token"));
        verify(analogyResults,never()).publish(any(),any());
        assertTrue(analogyWorker.runOne(),"다음 프로세스는 표시가 끊기기를 기다리지 않고 바로 이어 돈다");
        assertEquals(List.of("completed","0","1"),run(job,"status","requeues","cards"));
    }
    @Test void anEmbeddingRetransmissionWaitsWhileAGeneralAnalysisRuns() throws Exception {
        UUID a=pair("독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        // 다른 계정의 분석이다(이 계정의 분석이 끝나지 않았으면 추천 실행을 선점하지 않는다).
        UUID other=foreign("/api/notes",Map.of("title","W","body","다른 노트"));
        UUID waiting=UUID.fromString(json(call("POST","/api/notes/"+other+"/analysis",null,otherBearer).andExpect(status().isAccepted())).path("id").asString());
        int first=server.analogy.count("/embeddings")+1;
        server.analogy.failures.put("/embeddings#"+first,"503");
        var held=new java.util.concurrent.atomic.AtomicReference<com.example.capstone.analysis.worker.AnalysisPipeline.Work>();
        var resent=new java.util.concurrent.atomic.AtomicLong();
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/embeddings")) return;
            // 첫 전송이 서버에 닿은 사이에 일반 분석이 시작된다(503 뒤 재전송이 그 분석을 기다려야 한다).
            if(count==first) { var claimed=work.claim();assertEquals(waiting,claimed.id());held.set(claimed); }
            if(count==first+1) resent.set(System.nanoTime());
        };
        long released;
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            for(long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);held.get()==null && System.nanoTime()-until<0;) Thread.sleep(50);
            assertNotNull(held.get());
            for(long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);System.nanoTime()-until<0;) Thread.sleep(50);
            released=System.nanoTime();work.fail(held.get(),"CANCELLED");
            assertTrue(future.get(30,TimeUnit.SECONDS));
        }
        assertTrue(resent.get()-released>0,"재전송은 일반 분석이 끝난 뒤에 나간다");
        assertEquals(List.of("completed","1"),run(job,"status","cards"));
        assertEquals(2,jdbc.queryForObject("select attempts from analysis_stage where job_id=? and operation='EMBEDDINGS'",Integer.class,job));
    }

    // ---- 플래그, 노트 삭제, 실패 격리, 사용자 범위

    @Test void aRunWhoseOwnerTurnedTheFeatureOffWhileQueuedIsSkippedAndOneTurnedOffWhileRunningFinishes() throws Exception {
        UUID a=pair("독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        flag(false,"developers");
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("skipped","DISABLED","0"),run(job,"status","reason","durationMs"));
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains),server.paths.toString());
        flag(true,"all");
        server.analogy.blockPath="/analogy/mappings";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        job=submit(a);assertTrue(worker.runOne());
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS));
            flag(false,"developers");
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
        } finally { server.analogy.release.countDown(); }
        assertEquals(List.of("completed","1"),run(job,"status","cards"),"도는 중에 꺼지면 끝까지 돌려 카드를 저장한다");
        assertEquals(1,published(job).size());
    }
    @Test void deletingTheRequestedNoteClosesItsQueuedAndRunningRunsWithoutCards() throws Exception {
        UUID a=pair("독점","상한");
        UUID queued=submit(a);assertTrue(worker.runOne());
        server.analogy.blockPath="/analogy/mappings";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        UUID other=note("A2",topic("데이터베이스"),body("개요","독점","상한"));drainIdle();
        UUID running=submit(other);assertTrue(worker.runOne());
        jdbc.update("update analysis_analogy_run set queued_at=queued_at+interval '1 hour' where job_id=?",queued);    // 실행 중으로 만들 것을 먼저 집게 한다
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS));
            assertEquals("running",run(running,"status").getFirst());
            call("DELETE","/api/notes/"+a,null).andExpect(status().isNoContent());
            call("DELETE","/api/notes/"+other,null).andExpect(status().isNoContent());
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
        } finally { server.analogy.release.countDown(); }
        assertEquals(List.of("skipped","SUPERSEDED","0"),run(queued,"status","reason","cards"));
        assertEquals(List.of("partial","SUPERSEDED","0"),run(running,"status","reason","cards"));
        verify(analogyResults,never()).publish(any(),any());
        assertFalse(analogyWorker.runOne());
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_job where id in (?,?) and status='succeeded'",Integer.class,queued,running),"작업 행은 남는다(V24)");
    }
    @Test void whenTheGeneralAnalysisFailsTheJobFailsAsBeforeAndNoRunIsQueued() throws Exception {
        UUID a=pair("독점");
        server.generalFailures.put("/extract",503);
        UUID job=submit(a);assertTrue(worker.runOne());
        assertEquals(List.of("failed","UNAVAILABLE"),List.of(jdbc.queryForObject("select status from analysis_job where id=?",String.class,job),
                jdbc.queryForObject("select failure_code from analysis_job where id=?",String.class,job)));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_analogy_run where job_id=?",Integer.class,job));
        assertFalse(analogyWorker.runOne());
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains),server.paths.toString());
    }
    @Test void runsOfTwoUsersInOneQueueEachWriteOnlyTheirOwnUsersData() throws Exception {
        UUID a=pair("독점","상한");
        UUID foreignNetwork=foreign("/api/topics",Map.of("name","네트워크")),foreignOs=foreign("/api/topics",Map.of("name","운영체제"));
        UUID fa=foreign("/api/notes",Map.of("title","FA","topicId",foreignNetwork,"body",body("개요","독점","상한")));
        UUID fb=foreign("/api/notes",Map.of("title","FB","topicId",foreignOs,"body",body("개요","독점","상한")));
        drainIdle();server.paths.clear();server.requests.clear();
        UUID mine=submit(a);
        UUID theirs=UUID.fromString(json(call("POST","/api/notes/"+fa+"/analysis",null,otherBearer).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(worker.runOne());assertTrue(worker.runOne());
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_analogy_run where job_id in (?,?) and status='queued'",Integer.class,mine,theirs));
        assertTrue(analogyWorker.runOne());assertTrue(analogyWorker.runOne());
        assertEquals("completed",run(mine,"status").getFirst());assertEquals("completed",run(theirs,"status").getFirst());
        for(UUID job:List.of(mine,theirs)) {
            UUID owner=jdbc.queryForObject("select user_id from analysis_job where id=?",UUID.class,job);
            List<AnalogyCard> cards=published(job);assertEquals(1,cards.size());
            for(AnalogyCard card:cards) for(UUID note:List.of(card.a().noteId(),card.b().noteId()))
                assertEquals(owner,jdbc.queryForObject("select user_id from note where id=?",UUID.class,note));
            for(JsonNode request:server.requests) {
                if(!request.path("context").path("analysisJobId").asString().equals(job.toString())) continue;
                assertEquals(owner.toString(),request.path("context").path("userId").asString());
                String raw=request.toString();
                for(UUID foreign:owner.equals(userId)?List.of(fa,fb):List.of(a,jdbc.queryForObject("select id from note where user_id=? and title='B'",UUID.class,userId)))
                    assertFalse(raw.contains(foreign.toString()),"다른 사용자의 노트 id");
            }
        }
        verify(analogyResults,times(2)).publish(argThat(w->w.userId().equals(jdbc.queryForObject("select user_id from analysis_job where id=?",UUID.class,w.id()))),any());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_stage s join analysis_job j on j.id=s.job_id where s.job_id in (?,?) and s.user_id<>j.user_id",Integer.class,mine,theirs));
        assertEquals(0,jdbc.queryForObject("select count(*) from analogy_memo m join note n on n.id=m.note_id where n.user_id<>m.user_id",Integer.class));
        assertEquals(0,jdbc.queryForObject("select count(*) from analogy_memo m join note n on n.id=m.other_note_id where n.user_id<>m.user_id",Integer.class));
    }

    @Test void sameInputIsNotSentAgainAndAnEditedNoteIsTheOnlyOneReindexed() throws Exception {
        UUID network=topic("네트워크"),os=topic("운영체제");
        UUID a=note("A",network,body("개요","독점","상한")),b=note("B",os,body("개요","독점","상한"));
        drainIdle();
        UUID first=submit(a);run(first);
        List<AnalogyCard> before=published(first);assertEquals(1,before.size());
        server.paths.clear();server.requests.clear();clearInvocations(analogyResults);
        UUID second=submit(a);run(second);
        assertTrue(server.paths.stream().noneMatch(ANALOGY_PATHS::contains),server.paths.toString());
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:%'",Integer.class,second));
        assertEquals(before,published(second));
        assertEquals(List.of("completed","0","1"),run(second,"status","attempts","cards"),"보관한 결과를 다시 쓴 것은 시도로 세지 않는다");
        // A의 한 문단만 고친다. A만 다시 나누고, 글이 그대로인 문단과 B는 임베딩을 다시 만들지 않는다.
        var bParagraphs=jdbc.queryForList("select id::text from note_paragraph where note_id=? order by ordinal",String.class,b);
        String unchanged=jdbc.queryForObject("select body from note_paragraph where note_id=? and ordinal=0",String.class,a);
        int version=jdbc.queryForObject("select version from note where id=?",Integer.class,a);
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body","개요"+section("독점")+section("병합")+"\n","version",version))).andExpect(status().isOk());
        server.paths.clear();server.requests.clear();
        run(submit(a));
        assertEquals(1,count("/analogy/paragraphs"));
        assertEquals(a.toString(),server.requests.stream().filter(r->r.has("note") && r.path("profileVersion").asString().startsWith("analogy-")).findFirst().orElseThrow().path("note").path("noteId").asString());
        var embedded=server.requests.stream().filter(r->r.has("expectedDimensions")).flatMap(r->r.path("items").valueStream()).map(i->i.path("text").asString()).toList();
        assertTrue(embedded.stream().anyMatch(t->t.contains("병합")),embedded.toString());
        assertTrue(embedded.stream().noneMatch(t->t.endsWith(unchanged)),"글이 그대로인 문단은 다시 임베딩하지 않는다");
        assertEquals(bParagraphs,jdbc.queryForList("select id::text from note_paragraph where note_id=? order by ordinal",String.class,b));
    }

    @Test void hypothesisEmbeddingsAreKeptPerBatchSoTheNextAnalysisDoesNotResendAFinishedBatch() throws Exception {
        UUID a=pair("독점","상한");
        // 가상 대응 글이 길어 가상 대응 둘이 임베딩 묶음 둘로 나뉜다. 그 가운데 뒤에 도착한 묶음이 실패한다.
        server.analogy.longHypotheses=true;
        server.analogy.failures.put("/embeddings#"+(server.analogy.count("/embeddings")+2),"garbage");
        UUID first=submit(a);run(first);
        assertEquals(List.of("failed","INVALID_RESPONSE"),run(first,"status","reason"));
        assertEquals(2,server.requests.stream().filter(r->r.has("expectedDimensions")).count(),server.paths.toString());
        assertEquals(1,jdbc.queryForObject("select count(*) from analogy_memo where user_id=? and stage='hypothesis' and vectors is not null",Integer.class,userId),
                "끝난 묶음의 가상 대응은 벡터까지 보관한다");
        // 다음 분석은 끝나지 않은 가상 대응의 묶음 하나만 보낸다.
        server.paths.clear();server.requests.clear();
        UUID second=submit(a);run(second);
        assertEquals(1,server.requests.stream().filter(r->r.has("expectedDimensions")).count(),server.paths.toString());
        assertEquals(0,count("/analogy/hypotheses"));
        assertEquals("completed",run(second,"status").getFirst());
        assertEquals(2,jdbc.queryForObject("select count(*) from analogy_memo where user_id=? and stage='hypothesis' and vectors is not null",Integer.class,userId));
    }

    @Test void heartbeatKeepsTheRunLeaseWhileTheFlowRuns() throws Exception {
        UUID a=pair("독점");
        server.analogy.blockPath="/analogy/mappings";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        UUID job=submit(a);assertTrue(worker.runOne());
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS));
            Instant before=jdbc.queryForObject("select lease_until from analysis_analogy_run where job_id=?",java.sql.Timestamp.class,job).toInstant();
            // 이 시험의 heartbeat는 1초마다다(운영 기본 10초). 정해진 시간만큼 자지 않고, 느린 환경을 생각해 30초까지 lease가 늘어나기를 기다린다.
            Instant after=before;
            for(long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);!after.isAfter(before) && System.nanoTime()-until<0;) {
                Thread.sleep(200);
                after=jdbc.queryForObject("select lease_until from analysis_analogy_run where job_id=?",java.sql.Timestamp.class,job).toInstant();
            }
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
            assertTrue(after.isAfter(before),before+" -> "+after);
        } finally { server.analogy.release.countDown(); }
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
        assertEquals(1,published(job).size());
        assertEquals(List.of("completed","null"),run(job,"status","lease_token"),"끝나면 표시를 지운다");
    }

    @Test void idleFillIndexesOnlyEnabledAccountsOneCallAtATimeAndYields() throws Exception {
        flag(true,"developers");
        var developer=users.saveAndFlush(new AppUser("dev@example.com","개발자",Instant.now()));
        identities.saveAndFlush(new UserIdentity(developer.getId(),"google",UUID.randomUUID().toString(),developer.getEmail(),true,Instant.now()));
        String devBearer=tokens.issue(developer.getId());
        UUID devNote=UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(Map.of("title","D","body",body("개요","독점","상한"))),devBearer).andExpect(status().isCreated())).path("id").asString());
        UUID plain=note("N",null,body("개요","독점","상한"));
        int calls=0;
        while(true) {
            int before=server.paths.size();boolean worked=worker.runOne();
            assertTrue(server.paths.size()-before<=1,"한 번에 AI 호출 하나");
            if(!worked) break;
            assertTrue(++calls<20);
        }
        assertEquals("ready",jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,devNote));
        assertEquals(0,jdbc.queryForObject("select count(*) from note_paragraph_index where note_id=?",Integer.class,plain));
        // 분석 작업이 생기면 재전송 전에 양보하고, 양보는 실패로 세지 않는다.
        flag(true,"all");
        UUID waiting=note("W",null,"기다리는 노트");
        server.analogy.failures.put("/analogy/paragraphs","503");
        server.analogy.onCall=(path,count)->{ if(path.equals("/analogy/paragraphs")) jdbc.update("update note set analysis_rerequested=true where id=?",waiting); };
        server.paths.clear();
        assertTrue(worker.runOne());
        assertEquals(1,count("/analogy/paragraphs"));
        assertEquals(0,jdbc.queryForObject("select count(*) from note_paragraph_index where note_id=?",Integer.class,plain));
    }

    @Test void cardsWhoseOtherNoteChangedDuringTheFlowAreNotPublished() throws Exception {
        // B가 작업 문서(가장 최근에 고친 20개)에 들지 않아야 B를 고쳐도 작업이 대체되지 않는다.
        UUID b=note("B",topic("운영체제"),body("개요","독점","상한"));
        for(int i=0;i<20;i++) note("메모"+i,null,"짧은 메모 "+i);
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));
        drainIdle();server.paths.clear();server.requests.clear();clearInvocations(analogyResults);
        String changed="앞에 한 줄을 더했다.\n"+body(b);
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/verifications/analogies") || count!=1) return;
            try { call("PUT","/api/notes/"+b,mapper.writeValueAsString(Map.of("title","B","body",changed,"version",0))).andExpect(status().isOk()); }
            catch(Exception e) { throw new IllegalStateException(e); }
        };
        UUID job=submit(a);run(job);
        assertEquals(1,count("/verifications/analogies"),"흐름은 그대로 끝까지 돈다");
        verify(analogyResults,never()).publish(any(),any());
        assertEquals(List.of("completed","0"),run(job,"status","cards"));
    }

    @Test void aParagraphWhoseHypothesisFailedStillQueriesWithTheParagraphRankingOnly() throws Exception {
        UUID a=pair("독점","상한");
        server.analogy.hypothesesFailed=true;
        UUID job=submit(a);run(job);
        var sent=server.paths.stream().filter(p->ANALOGY_PATHS.contains(p) || p.equals("/embeddings")).toList();
        assertEquals(List.of("/analogy/hypotheses","/analogy/rankings"),sent.subList(0,2),"가상 대응 글이 없으니 임베딩 없이 기준 순위로 고르기를 부른다");
        assertEquals(List.of("/analogy/mappings","/verifications/analogies"),sent.subList(2,sent.size()));
        assertEquals(2,server.requests.stream().filter(r->r.has("queries")).mapToInt(r->r.path("queries").size()).sum());
        assertEquals(1,published(job).size());
        for(AnalogyCard card:published(job)) assertTrue(card.similarity()>0.9,"검색 유사도는 두 문단 임베딩의 코사인이다: "+card.similarity());
        assertEquals(List.of("completed","2","1"),run(job,"status","queries","cards"));
    }

    @Test void tooManyCandidateParagraphsStopTheFlowWithInputLimitBeforeAnyLlmCall() throws Exception {
        // 이 시험의 후보 문단 안전 상한은 40개다.
        note("B",topic("운영체제"),body("B>C",java.util.stream.IntStream.range(0,41).mapToObj(i->"항목"+i).toArray(String[]::new)));
        UUID a=note("A",topic("네트워크"),body("A>B","독점","상한"));
        drainIdle();server.paths.clear();
        UUID job=submit(a);run(job);
        assertEquals(List.of("failed","INPUT_LIMIT","41","0"),run(job,"status","reason","candidates","cards"));
        assertTrue(server.paths.stream().noneMatch(p->p.equals("/analogy/hypotheses") || p.equals("/analogy/rankings")),server.paths.toString());
        assertEquals(1,jdbc.queryForObject("select count(*) from analysis_result where job_id=? and kind='graph'",Integer.class,job),"기존 흐름의 결과가 게시된다");
        assertFalse(configuration.quarantined());
    }

    @Test void idleFillTakesTurnsAmongUsersAndRestsUntilANoteIsSaved() throws Exception {
        UUID mine=note("M1",null,"짧은 메모 하나");note("M2",null,"짧은 메모 둘");
        for(String title:List.of("O1","O2")) call("POST","/api/notes",mapper.writeValueAsString(Map.of("title",title,"body","다른 사용자의 짧은 메모 "+title)),otherBearer).andExpect(status().isCreated());
        server.paths.clear();server.requests.clear();
        for(int i=0;i<4;i++) assertTrue(worker.runOne());
        List<String> owners=server.requests.stream().filter(r->r.has("note") && r.path("profileVersion").asString().startsWith("analogy-")).map(r->r.path("context").path("userId").asString()).toList();
        assertEquals(4,owners.size(),server.paths.toString());
        assertNotEquals(owners.get(0),owners.get(1),"사용자를 돌아가며 고른다: "+owners);
        assertNotEquals(owners.get(2),owners.get(3),"사용자를 돌아가며 고른다: "+owners);
        // 색인할 노트가 없으면 쉰다. 저장 경로를 거치지 않고 본문을 바꾸면 쉬는 동안 조회하지 않는다.
        assertFalse(worker.runOne());
        jdbc.update("update note set body='바뀐 짧은 메모',version=version+1 where id=?",mine);
        server.paths.clear();
        assertFalse(worker.runOne());
        assertEquals(0,count("/analogy/paragraphs"));
        // 노트를 저장하면 깨어나 다음 차례에 색인한다.
        note("M3",null,"짧은 메모 셋");
        assertTrue(worker.runOne());
        assertEquals(1,count("/analogy/paragraphs"));
        drainIdle();
        assertEquals("ready",jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,mine));
    }

    @Test void idleTimeDeletesMemosUnusedForLongOnlyWhileTheFeatureIsOn() throws Exception {
        UUID a=note("A",null,"짧은 메모");
        String insert="insert into analogy_memo(user_id,note_id,stage,input_sha256,value,used_at) values (?,?,'ranking',?,'{}'::jsonb,now()-cast(? as interval))";
        jdbc.update(insert,userId,a,"1".repeat(64),"40 days");jdbc.update(insert,userId,a,"2".repeat(64),"1 day");
        flag(false,"developers");
        assertFalse(worker.runOne());
        assertEquals(2,count("analogy_memo",userId),"꺼져 있으면 지우지 않는다");
        flag(true,"all");
        drainIdle();
        assertEquals(List.of("2".repeat(64)),jdbc.queryForList("select input_sha256 from analogy_memo where user_id=?",String.class,userId),"30일 넘게 쓰지 않은 행만 지운다");
    }

    @Test void aNoteDeletedWhileItIsBeingSegmentedLeavesNothingBehind() throws Exception {
        UUID gone=note("G",null,body("개요","독점","상한"));
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/analogy/paragraphs")) return;
            try { call("DELETE","/api/notes/"+gone,null).andExpect(status().isNoContent()); }
            catch(Exception e) { throw new IllegalStateException(e); }
        };
        assertTrue(worker.runOne());
        assertEquals(1,count("/analogy/paragraphs"));
        assertEquals(0,jdbc.queryForObject("select count(*) from note_paragraph_index where note_id=?",Integer.class,gone));
        assertEquals(0,jdbc.queryForObject("select count(*) from note_paragraph where note_id=?",Integer.class,gone));
        assertFalse(worker.runOne());
    }

    @Test void aParagraphUnderVeryLongHeadingsIsIndexedWithAShortenedPositionKey() throws Exception {
        // 따옴표 200자 제목 여섯 겹: JSON 이스케이프로 위치 키가 2,000자를 넘는다.
        String quotes="\"".repeat(200);var body=new StringBuilder();
        for(int level=1;level<=6;level++) body.append("#".repeat(level)).append(' ').append(quotes).append('\n');
        String text=section("독점").substring(section("독점").indexOf("첫째"));
        UUID deep=note("D",null,body.append('\n').append(text).append('\n').toString());
        drainIdle();
        assertEquals("ready",jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,deep));
        String key=jdbc.queryForObject("select position_key from note_paragraph where note_id=?",String.class,deep);
        String full=String.valueOf(new tools.jackson.databind.ObjectMapper().valueToTree(java.util.Collections.nCopies(6,quotes)))+"#0#0";
        assertTrue(full.length()>2000);
        assertEquals("sha256:"+com.example.capstone.analysis.client.AiResponseValidator.hash(full),key,"긴 키는 해시로 줄이고 같은 문단이면 같은 키다");
        assertEquals(key,com.example.capstone.analysis.service.AnalogyIndexService.positionKey(java.util.Collections.nCopies(6,quotes),0,0));
        assertEquals("[\"a b\"]#1#0",com.example.capstone.analysis.service.AnalogyIndexService.positionKey(List.of(" A  B "),1,0),"짧은 키는 그대로다");
    }

    @Test void noParagraphsOrNoCandidatesSkipAfterIndexing() throws Exception {
        UUID shortNote=note("S",topic("네트워크"),"짧은 노트");
        UUID job=submit(shortNote);run(job);
        assertEquals(List.of("skipped","NO_PARAGRAPHS","0"),run(job,"status","reason","durationMs"));
        UUID lonely=note("L",topic("운영체제"),body("개요","독점"));
        job=submit(lonely);run(job);
        assertEquals(List.of("skipped","NO_CANDIDATES"),run(job,"status","reason"));
    }

    // ---- 임베딩은 하나씩, 가상 대응은 문단 임베딩과 겹쳐서, 대응 작성은 묶음으로 동시에

    @Test void analogyEmbeddingRequestsOfAFlowAreSentOneAtATime() throws Exception {
        note("B",topic("운영체제"),body("개요","항목0","항목1"));drainIdle();server.paths.clear();server.requests.clear();
        // A는 색인되지 않았고 문단이 많아 문단 임베딩이 묶음 둘 이상이다. 가상 대응 글이 길어 가상 대응 글 임베딩도 묶음이 여럿이다.
        UUID a=note("A",topic("네트워크"),body("개요",java.util.stream.IntStream.range(0,16).mapToObj(i->"항목"+i).toArray(String[]::new)));
        server.analogy.longHypotheses=true;
        server.analogy.failureFor=(path,request)->path.equals("/embeddings")?"sleep:80":null;
        UUID job=submit(a);run(job);
        assertTrue(embeddings()>=4,"묶음이 여럿이어야 겹침을 볼 수 있다");
        assertEquals(1,server.analogy.peak.get("/embeddings"),"추천용 임베딩 요청은 어느 순간에도 하나만 나가 있다");
        assertEquals(16,jdbc.queryForObject("select count(*) from note_paragraph where note_id=? and embedding is not null",Integer.class,a),"문단 임베딩은 모두 저장된다");
        assertEquals("completed",run(job,"status").getFirst());
    }

    @Test void theRunUsesAtMostAllButOneOfTheAiCallSlots() throws Exception {
        note("B",topic("운영체제"),body("개요","항목0","항목1"));drainIdle();
        // A는 나뉘었지만 임베딩되지 않았고(실행 앞 색인이 상한까지 실패한 노트) 질의 문단이 24개라 가상 대응이 세 요청으로 나뉘어 문단 임베딩과 함께 나간다
        // (자리 제한이 없으면 넷이 겹친다).
        UUID a=note("A",topic("네트워크"),body("개요",java.util.stream.IntStream.range(0,24).mapToObj(i->"항목"+i).toArray(String[]::new)));
        UUID job=submit(a);assertTrue(worker.runOne());giveUpIndexingAhead(a);
        server.paths.clear();server.requests.clear();server.analogy.clearPeaks();
        // 가상 대응·임베딩 요청을 서버에서 붙잡는다. 셋이 들어오면 붙잡힌 동안 넷째는 자리를 얻지 못해 들어오지 못한다.
        var entered=new CountDownLatch(3);var release=new CountDownLatch(1);var arrived=new java.util.concurrent.atomic.AtomicInteger();
        server.analogy.failureFor=(path,request)->{
            if(path.equals("/analogy/hypotheses") || path.equals("/embeddings")) {
                arrived.incrementAndGet();entered.countDown();
                try { release.await(30,TimeUnit.SECONDS); } catch(InterruptedException e) { throw new IllegalStateException(e); }
            }
            return null;
        };
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(entered.await(20,TimeUnit.SECONDS),"세 요청이 동시에 들어와 있다");
            // 붙잡은 동안에는 넷째가 들어올 수 없다(자리를 내주는 요청이 없다). 잠깐 두고 봐도 셋 그대로다.
            for(long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(500);System.nanoTime()-until<0;) Thread.sleep(50);
            assertEquals(3,arrived.get(),server.paths.toString());assertEquals(3,server.analogy.peakAll);
            release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
        } finally { release.countDown(); }
        assertEquals(List.of("completed","24"),run(job,"status","queries"));
        assertEquals(3,count("/analogy/hypotheses"));
        assertEquals(3,server.analogy.peakAll,"추천의 AI 동시 호출은 BE 전체 자리(4) 가운데 하나를 남긴 3자리까지다: "+server.analogy.peak);
    }

    @Test void hypothesesStartWhileTheParagraphEmbeddingIsStillInFlight() throws Exception {
        note("B",topic("운영체제"),body("개요","독점","상한"));drainIdle();server.paths.clear();server.requests.clear();
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));
        // 실행 앞 색인이 상한까지 실패한 노트는 흐름의 1단계가 문단을 임베딩한다.
        UUID job=submit(a);assertTrue(worker.runOne());giveUpIndexingAhead(a);server.paths.clear();server.requests.clear();
        server.analogy.blockPath="/embeddings";server.analogy.entered=new CountDownLatch(1);server.analogy.release=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=executor.submit(analogyWorker::runOne);
            assertTrue(server.analogy.entered.await(20,TimeUnit.SECONDS),"문단 임베딩 요청이 막혀 있다");
            for(long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);count("/analogy/hypotheses")==0 && System.nanoTime()-until<0;) Thread.sleep(50);
            assertEquals(1,count("/analogy/hypotheses"),"문단 임베딩이 끝나기 전에 가상 대응 요청이 나간다: "+server.paths);
            assertEquals(1,embeddings(),"가상 대응 글 임베딩은 문단 임베딩이 끝난 뒤에 나간다");
            server.analogy.release.countDown();
            assertTrue(future.get(30,TimeUnit.SECONDS));
        } finally { server.analogy.release.countDown(); }
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job));
        assertEquals(2,embeddings());assertEquals(1,server.analogy.peak.get("/embeddings"));
        assertEquals(List.of("completed","2","1"),run(job,"status","queries","cards"));
    }

    @Test void flowEndingConditionsStillIndexTheNoteButNeverCallTheHypothesisModel() throws Exception {
        // NO_CANDIDATES: 견줄 노트가 없다. 문단 임베딩은 만들어 저장하고(이 노트가 나중에 다른 노트의 후보가 된다) 가상 대응은 부르지 않는다.
        UUID lonely=note("L",topic("운영체제"),body("개요","독점","상한"));
        UUID job=submit(lonely);run(job);
        assertEquals(List.of("skipped","NO_CANDIDATES"),run(job,"status","reason"));
        assertEquals(0,count("/analogy/hypotheses"));assertEquals(1,embeddings());
        assertEquals(List.of("2","ready"),List.of(String.valueOf(jdbc.queryForObject("select count(*) from note_paragraph where note_id=? and embedding is not null",Integer.class,lonely)),
                jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,lonely)));
        // INPUT_LIMIT: 후보 문단이 안전 상한(40개)을 넘는다. 이때도 문단 임베딩은 만들어 저장한다.
        note("B",topic("네트워크"),body("B>C",java.util.stream.IntStream.range(0,41).mapToObj(i->"항목"+i).toArray(String[]::new)));drainIdle();
        UUID a=note("A",topic("데이터베이스"),body("A>B","독점","상한"));
        server.paths.clear();server.requests.clear();
        job=submit(a);run(job);
        assertEquals(List.of("failed","INPUT_LIMIT","43","0"),run(job,"status","reason","candidates","cards"));
        assertTrue(server.paths.stream().noneMatch(p->p.equals("/analogy/hypotheses") || p.equals("/analogy/rankings")),server.paths.toString());
        assertEquals(1,embeddings());
        assertEquals("ready",jdbc.queryForObject("select status from note_paragraph_index where note_id=?",String.class,a));
        assertEquals(2,jdbc.queryForObject("select count(*) from note_paragraph where note_id=? and embedding is not null",Integer.class,a));
        // NO_PARAGRAPHS: 임베딩할 문단이 없다.
        UUID tiny=note("S",topic("보안"),"짧은 노트");
        server.paths.clear();server.requests.clear();
        job=submit(tiny);run(job);
        assertEquals(List.of("skipped","NO_PARAGRAPHS"),run(job,"status","reason"));
        assertEquals(0,count("/analogy/hypotheses"));assertEquals(0,embeddings());
    }

    /** 대응 작성·검사 요청이 어느 문단 쌍(표지 단어 순서)에 대한 것인지. */
    private static final List<String> RANKED=List.of("독점","상한","선점","경쟁","기록","복구");
    private static int rank(JsonNode request) {
        String quote=request.path("a").path("quote").asString();
        for(int i=0;i<RANKED.size();i++) if(quote.contains(RANKED.get(i))) return i;
        return -1;
    }
    private static String section(AnalogyCard card) { return card.a().headingPath().getFirst(); }
    /** 순위가 뒤인 후보의 응답이 먼저 오게 한다(순위 k의 요청마다 (5-k)*150ms). */
    private void reverseCompletionOrder() {
        server.analogy.failureFor=(path,request)->path.equals("/analogy/mappings") || path.equals("/verifications/analogies")?"sleep:"+(5-rank(request))*150:null;
    }

    @Test void mappingsRunInTwoConcurrentBatchesAndKeepTheCardsAndOrderOfOneAtATime() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점","경쟁","기록","복구");
        reverseCompletionOrder();
        // 순위 0은 대응이 없고(none) 순위 2는 검사에서 떨어진다. 하나씩 돌리면 순위 4에서 카드 셋이 차서 5는 부르지 않는다.
        server.analogy.mappingFor=request->rank(request)==0?"none":"card";
        server.analogy.verdictFor=request->rank(request)==2?"idea-fail":"pass";
        UUID job=submit(a);run(job);
        List<AnalogyCard> cards=published(job);
        assertEquals(List.of("상한 절","경쟁 절","기록 절"),cards.stream().map(AnalogyFlowIntegrationTest::section).toList(),"하나씩 돌릴 때와 같은 카드가 순위 순서로 남는다");
        // 첫 묶음은 순위 0~2, 둘째 묶음은 3~5다. 5의 결과는 버려지지만 이미 부른 호출이라 시도로 센다(하나씩이면 5번이다).
        assertEquals(6,count("/analogy/mappings"));assertEquals(5,count("/verifications/analogies"));
        assertEquals(List.of("completed","6","3"),run(job,"status","attempts","cards"));
        assertEquals(6,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:map:%'",Integer.class,job));
        assertEquals(5,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:verify:%'",Integer.class,job));
    }

    @Test void secondBatchOfMappingsIsNotSentWhenTheFirstBatchFillsTheFreeSlots() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점","경쟁","기록","복구");
        reverseCompletionOrder();
        UUID job=submit(a);run(job);
        assertEquals(List.of("독점 절","상한 절","선점 절"),published(job).stream().map(AnalogyFlowIntegrationTest::section).toList());
        assertEquals(3,count("/analogy/mappings"),"첫 묶음에서 빈자리가 차면 둘째 묶음은 돌지 않는다");assertEquals(3,count("/verifications/analogies"));
        assertEquals(List.of("completed","3","3"),run(job,"status","attempts","cards"));
    }

    @Test void resultsOfCandidatesAfterTheFilledSlotsAreDiscardedEvenIfTheyFinishFirst() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점","경쟁","기록","복구");
        when(analogyResults.openCardCount(userId,a)).thenReturn(2);       // 빈자리 하나
        reverseCompletionOrder();
        UUID job=submit(a);run(job);
        assertEquals(List.of("독점 절"),published(job).stream().map(AnalogyFlowIntegrationTest::section).toList(),"순위가 가장 앞선 후보의 카드만 남는다");
        assertEquals(3,count("/analogy/mappings"));assertEquals(List.of("completed","3","1"),run(job,"status","attempts","cards"));
    }

    @Test void aVerifiedReplacementIsKeptAfterAnAdditionFillsTheLastSlot() throws Exception {
        UUID a=distinctCounterparts("독점","상한");
        when(analogyResults.openCardCount(userId,a)).thenReturn(2);
        when(analogyResults.available(eq(userId),eq(a),anyList())).thenAnswer(call->{
            List<AnalogyResultRepository.Pair> pairs=call.getArgument(2);
            var slots=new java.util.HashMap<AnalogyResultRepository.Pair,AnalogyResultRepository.Slot>();
            for(var pair:pairs) slots.put(pair,pair.a().headingPath().contains("상한 절")
                    ?AnalogyResultRepository.Slot.REPLACE:AnalogyResultRepository.Slot.ADD);
            return slots;
        });
        UUID job=submit(a);run(job);
        assertEquals(List.of("독점 절","상한 절"),published(job).stream().map(AnalogyFlowIntegrationTest::section).toList());
        assertEquals(List.of("completed","2","2"),run(job,"status","attempts","cards"));
    }

    @Test void aWeakerEarlierQueryDoesNotBreakATieForItsCounterpart() throws Exception {
        UUID os=topic("운영체제");
        UUID b=note("B",os,body("개요","독점","선점")),c=note("C",os,body("개요","상한"));
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한","선점"));
        drainIdle();
        // q0은 B에서 낮은 점수, q1은 C에서 최고 점수, q2는 B에서 같은 최고 점수다.
        float[] weak=new float[1024];weak[100]=1;weak[1023]=0.1f;
        assertEquals(1,jdbc.update("update note_paragraph set embedding=decode(?,'base64') where note_id=? and ordinal=0",
                com.example.capstone.analysis.service.AnalogyIndexService.encode(weak),b));
        when(analogyResults.openCardCount(userId,a)).thenReturn(2);
        UUID job=submit(a);run(job);
        assertEquals(c,published(job).getFirst().b().noteId());
        assertEquals("상한 절",section(published(job).getFirst()));
        assertEquals(List.of("completed","2","1"),run(job,"status","attempts","cards"));
    }

    @Test void aFailedCandidateKeepsTheCardsAheadOfItAndDropsTheOnesBehind() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점");
        // 순위 1의 대응 작성이 계약 위반 응답이다. 순위 0은 통과하고 순위 2도 통과하지만 순위 1 뒤라 넣지 않는다.
        server.analogy.failureFor=(path,request)->path.equals("/analogy/mappings") && rank(request)==1?"422":null;
        UUID job=submit(a);run(job);
        assertEquals(List.of("독점 절"),published(job).stream().map(AnalogyFlowIntegrationTest::section).toList());
        assertEquals(List.of("partial","INVALID_RESPONSE","1"),run(job,"status","reason","cards"));
        assertFalse(configuration.quarantined());
    }

    @Test void whenSeveralCandidatesFailANewerAnalysisWinsOverAnOrdinaryFailure() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점");
        // 순위 1은 계약 위반 응답이고, 순위 2는 순위 0의 검사 요청이 닿은 뒤에 응답이 오면서 그 노트의 더 새 작업이 성공해 검사 앞에서 멈춘다.
        var firstVerifying=new CountDownLatch(1);
        server.analogy.failureFor=(path,request)->{
            if(path.equals("/analogy/mappings") && rank(request)==1) return "422";
            if(path.equals("/verifications/analogies") && rank(request)==0) firstVerifying.countDown();
            if(path.equals("/analogy/mappings") && rank(request)==2) {
                try { assertTrue(firstVerifying.await(30,TimeUnit.SECONDS));UUID newer=submit(a);assertTrue(worker.runOne());
                    assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,newer)); }
                catch(Exception e) { throw new IllegalStateException(e); }
            }
            return null;
        };
        UUID job=submit(a);assertTrue(worker.runOne());assertTrue(analogyWorker.runOne());
        assertEquals(List.of("partial","SUPERSEDED","0"),run(job,"status","reason","cards"),"실패가 여럿이면 lease 잃음 > 대체 > 그 밖의 순서로 하나를 고른다");
        verify(analogyResults,never()).publish(argThat(w->w.id().equals(job)),any());
    }

    @Test void aCandidateThatCannotBePreparedStopsTheBatchThereAndKeepsTheCardsAheadOfIt() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점");
        // 순위 2(선점)의 후보 문단 구간이 본문 밖을 가리키게 해 그 후보를 준비하다가 예외가 나게 한다(DB 읽기 실패를 흉내 내는 가장 가까운 방법이다).
        UUID b=jdbc.queryForObject("select id from note where user_id=? and title='B-선점'",UUID.class,userId);
        assertEquals(1,jdbc.update("update note_paragraph set end_offset=end_offset+100000 where note_id=?",b));
        UUID job=submit(a);run(job);
        assertEquals(List.of("독점 절","상한 절"),published(job).stream().map(AnalogyFlowIntegrationTest::section).toList(),"준비에 실패한 후보 앞 순위의 카드는 남는다");
        assertEquals(List.of("partial","INTERNAL","2"),run(job,"status","reason","cards"));
        assertEquals(2,count("/analogy/mappings"));
    }

    @Test void candidatesForTheSameCounterpartDoNotUseAnotherAttemptAfterTheFirstPasses() throws Exception {
        // 두 질의 문단과 두 후보 문단의 글이 모두 같아 두 후보의 보관 키가 같다. 고르기는 서로 다른 후보를 1위로 준다.
        UUID a=pair("독점","독점");
        server.analogy.rotateRankings=true;
        UUID job=submit(a);run(job);
        assertEquals(1,published(job).size());
        assertEquals(1,count("/analogy/mappings"),"같은 상대 노트에서 먼저 통과한 카드가 있으면 다시 쓰지 않는다");
        assertEquals(1,count("/verifications/analogies"));
        assertEquals(List.of("completed","1","1"),run(job,"status","attempts","cards"));
    }

    @Test void theNextParagraphPairIsTriedWhenTheFirstMappingIsDeclined() throws Exception {
        UUID a=pair("독점","상한","선점");
        var attempted=new java.util.concurrent.atomic.AtomicInteger();
        server.analogy.mappingFor=request->attempted.incrementAndGet()==1?"none":"card";
        UUID job=submit(a);run(job);
        assertEquals(2,count("/analogy/mappings"));
        assertEquals(1,count("/verifications/analogies"));
        assertEquals(1,published(job).size());
        assertEquals(List.of("completed","2","1"),run(job,"status","attempts","cards"));
    }

    @Test void aCandidateWithAMappedMemoOnlyVerifiesAndDoesNotUseAnAttempt() throws Exception {
        UUID a=distinctCounterparts("독점","상한","선점");
        // 첫 분석: 순위 1의 검사가 계약 위반 응답이라 그 후보는 대응 작성만 보관된다(mapped). 순위 0·2는 통과해 보관된다.
        server.analogy.failureFor=(path,request)->path.equals("/verifications/analogies") && rank(request)==1?"422":null;
        UUID first=submit(a);run(first);
        assertEquals(List.of("partial","INVALID_RESPONSE","1"),run(first,"status","reason","cards"));
        assertEquals(1,jdbc.queryForObject("select count(*) from analogy_memo where user_id=? and stage='mapping' and value->>'status'='mapped'",Integer.class,userId));
        server.analogy.failureFor=null;server.paths.clear();server.requests.clear();clearInvocations(analogyResults);
        // 둘째 분석: 세 후보가 한 묶음에 든다(보관한 결과를 쓰는 둘과 검사 전 하나). 대응 작성은 부르지 않고 순위 1의 검사만 부르며 시도로 세지 않는다.
        UUID second=submit(a);run(second);
        assertEquals(0,count("/analogy/mappings"));assertEquals(1,count("/verifications/analogies"));
        assertEquals(List.of("독점 절","상한 절","선점 절"),published(second).stream().map(AnalogyFlowIntegrationTest::section).toList());
        assertEquals(List.of("completed","0","3"),run(second,"status","attempts","cards"));
    }

    // ---- 실행 앞 색인(docs #85): 추천 worker는 줄의 맨 앞 계정의 대기 노트를 모두 색인한 뒤에 실행을 선점한다

    @Test void theWorkerIndexesEveryQueuedNoteOfTheAccountBeforeClaimingTheOldestRun() throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한")),b=note("B",topic("운영체제"),body("개요","독점","상한")),c=note("C",topic("데이터베이스"),body("개요","독점","상한"));
        UUID ja=submit(a),jb=submit(b),jc=submit(c);
        for(int i=0;i<3;i++) assertTrue(worker.runOne());
        assertEquals(3,jdbc.queryForObject("select count(*) from analysis_analogy_run where job_id in (?,?,?) and status='queued'",Integer.class,ja,jb,jc));
        UUID first=jdbc.queryForObject("select job_id from analysis_analogy_run where status='queued' order by queued_at,job_id limit 1",UUID.class);
        server.paths.clear();server.requests.clear();
        // 한 차례가 worker 주기를 기다리지 않고 세 노트의 분할과 문단 임베딩(노트마다 묶음 하나)을 이어 한 뒤 첫 실행을 선점해 돌린다.
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("/analogy/paragraphs","/embeddings","/analogy/paragraphs","/embeddings","/analogy/paragraphs","/embeddings"),server.paths.subList(0,6));
        assertEquals(2,jdbc.queryForObject("select count(*) from analysis_analogy_run where job_id in (?,?,?) and status='queued'",Integer.class,ja,jb,jc),"한 차례에 실행은 하나만 돈다");
        assertTrue(jdbc.queryForObject("select max(i.indexed_at)<(select started_at from analysis_analogy_run where job_id=?) from note_paragraph_index i where i.note_id in (?,?,?)",
                Boolean.class,first,a,b,c),"세 노트의 색인은 선점 전에 끝났다");
        // 첫 실행의 후보에는 나머지 두 노트의 문단(노트마다 둘)이 모두 들고, 흐름은 문단을 나누거나 임베딩하지 않는다(가상 대응 글의 임베딩만).
        assertEquals(List.of("completed","2","4"),run(first,"status","queries","candidates"));
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and operation='ANALOGY_PARAGRAPHS'",Integer.class,first));
        var flowEmbeddings=server.requests.stream().filter(r->r.has("expectedDimensions") && r.path("context").path("analysisJobId").asString().equals(first.toString())).toList();
        assertFalse(flowEmbeddings.isEmpty());
        for(JsonNode request:flowEmbeddings) for(var item:request.path("items")) assertTrue(item.path("itemId").asString().startsWith("g"),"가상 대응 글만 임베딩한다: "+request);
        // 나머지 실행도 서로를 후보로 본다.
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
        for(UUID job:List.of(ja,jb,jc)) assertEquals(List.of("completed","4"),run(job,"status","candidates"),job.toString());
        assertEquals(3,count("/analogy/paragraphs"),"노트마다 한 번만 나눈다");
    }

    @Test void aNoteWhoseIndexingKeepsFailingDoesNotStopTheQueue() throws Exception {
        note("B",topic("운영체제"),body("개요","독점","상한"));drainIdle();
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한")),c=note("C",topic("데이터베이스"),body("개요","독점","상한"));
        server.analogy.failureFor=(path,request)->path.equals("/analogy/paragraphs") && request.path("note").path("noteId").asString().equals(a.toString())?"422":null;
        UUID ja=submit(a);assertTrue(worker.runOne());UUID jc=submit(c);assertTrue(worker.runOne());
        server.paths.clear();
        for(int i=0;i<analogyProperties.attempts();i++) { assertTrue(analogyWorker.runOne());assertEquals("queued",run(ja,"status").getFirst()); }
        assertEquals(analogyProperties.attempts(),count("/analogy/paragraphs"));
        assertEquals(List.of("failed",String.valueOf(analogyProperties.attempts())),index(a,"status","attempts"));
        // 연속 실패가 상한에 닿은 노트는 기다리지 않는다. 같은 계정의 C를 색인한 뒤 A의 실행을 선점하고, 흐름의 1단계가 다시 시도한다. 뒤의 실행은 그대로 돈다.
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
        assertEquals(List.of("failed","INVALID_RESPONSE","0"),run(ja,"status","reason","cards"));
        assertEquals(analogyProperties.attempts()+2,count("/analogy/paragraphs"),"A를 한 번 더(흐름), C를 한 번 나눈다");
        assertEquals(List.of("completed","2"),run(jc,"status","candidates"));
        assertEquals(List.of("failed",String.valueOf(analogyProperties.attempts())),index(a,"status","attempts"),"흐름의 실패는 색인 상태에 세지 않는다");
    }

    @Test void runsThatBecomeStaleOrDisabledWhileWaitingAreClosedAndTheirNotesAreNotAwaited() throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한")),b=note("B",topic("운영체제"),body("개요","독점","상한")),c=note("C",topic("데이터베이스"),body("개요","독점","상한"));
        UUID ja=submit(a);assertTrue(worker.runOne());UUID jb=submit(b);assertTrue(worker.runOne());UUID jc=submit(c);assertTrue(worker.runOne());
        server.paths.clear();server.requests.clear();
        // 첫 걸음(A 분할)이 나가 있는 동안 B를 분석 뒤 고치고, C는 다시 분석해 더 새 작업이 성공한다.
        UUID[] newer={null};
        server.analogy.onCall=(path,count)->{
            if(!path.equals("/analogy/paragraphs") || count!=1) return;
            try {
                call("PUT","/api/notes/"+b,mapper.writeValueAsString(Map.of("title","B","body",body("개요","독점","상한","선점"),"version",0))).andExpect(status().isOk());
                newer[0]=submit(c);assertTrue(worker.runOne());
            } catch(Exception e) { throw new IllegalStateException(e); }
        };
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("skipped","SUPERSEDED"),run(jc,"status","reason"),"더 새 작업의 완료가 앞 대기 실행을 닫는다");
        assertEquals(List.of("skipped","SUPERSEDED","0"),run(jb,"status","reason","durationMs"),"고친 노트의 대기 실행은 다음 걸음 앞에서 닫는다");
        UUID newerJob=newer[0];
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
        assertEquals(List.of("completed","2"),run(ja,"status","candidates"),"C만 후보다(B는 기다리지 않아 색인이 낡았다)");
        assertEquals("completed",run(newerJob,"status").getFirst());
        assertTrue(server.requests.stream().noneMatch(r->r.path("profileVersion").asString().startsWith("analogy-") && r.path("note").path("noteId").asString().equals(b.toString())),
                "닫은 실행의 노트는 색인하지 않는다");
        // 기다리는 동안 기능이 꺼지면 색인하지 않고 DISABLED로 닫는다.
        UUID d=note("D",topic("보안"),body("개요","독점"));UUID jd=submit(d);assertTrue(worker.runOne());
        flag(false,"developers");server.paths.clear();
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("skipped","DISABLED","0"),run(jd,"status","reason","durationMs"));
        assertFalse(analogyWorker.runOne());
        assertTrue(server.paths.stream().noneMatch(p->ANALOGY_PATHS.contains(p) || p.equals("/embeddings")),server.paths.toString());
        assertEquals(0,jdbc.queryForObject("select count(*) from note_paragraph_index where note_id=?",Integer.class,d));
    }

    @Test void indexingAheadSendsNoEmbeddingWhileAGeneralAnalysisRunsButDoesNotYieldToAWaitingOne() throws Exception {
        note("B",topic("운영체제"),body("개요","독점","상한"));drainIdle();
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));
        UUID job=submit(a);assertTrue(worker.runOne());
        UUID other=note("W",null,"다른 노트");UUID waiting=submit(other);
        server.paths.clear();server.requests.clear();
        // 기다리는 분석 작업에는 양보하지 않는다. 분할이 나가 있는 동안 그 작업이 돌기 시작하면, 같은 차례의 다음 걸음(임베딩)은 보내지 않고 선점하지 않은 채 돌아온다.
        var held=new java.util.concurrent.atomic.AtomicReference<com.example.capstone.analysis.worker.AnalysisPipeline.Work>();
        server.analogy.onCall=(path,count)->{ if(path.equals("/analogy/paragraphs")) { var claimed=work.claim();assertEquals(waiting,claimed.id());held.set(claimed); } };
        assertTrue(analogyWorker.runOne());
        assertEquals(1,count("/analogy/paragraphs"));
        assertEquals(0,embeddings(),server.paths.toString());
        server.analogy.onCall=null;
        assertFalse(analogyWorker.runOne());assertFalse(analogyWorker.runOne());
        assertEquals(0,embeddings(),server.paths.toString());
        assertEquals("queued",run(job,"status").getFirst());
        assertEquals(0,jdbc.queryForObject("select attempts from note_paragraph_index where note_id=?",Integer.class,a),"보내지 못한 차례는 실패로 세지 않는다");
        work.fail(held.get(),"CANCELLED");
        assertTrue(analogyWorker.runOne());
        assertEquals("ready",index(a,"status").getFirst());
        assertEquals(List.of("completed","1"),run(job,"status","cards"),"일반 분석이 끝나면 같은 차례에서 임베딩한 뒤 선점해 돈다");
    }

    @Test void aRunIsNotClaimedWhileTheAccountStillHasAnalysisQueuedSoNotesSubmittedTogetherSeeEachOther() throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한")),c=note("C",topic("데이터베이스"),body("개요","독점","상한"));
        UUID ja=submit(a),jc=submit(c);
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,ja));
        assertEquals("pending",jdbc.queryForObject("select status from analysis_job where id=?",String.class,jc));
        // C의 분석이 대기 중이다. A는 색인하지만 선점하지 않는다.
        assertTrue(analogyWorker.runOne());
        assertEquals("ready",index(a,"status").getFirst());
        assertEquals("queued",run(ja,"status").getFirst());
        assertFalse(analogyWorker.runOne(),"할 일이 없으면 기다린다");
        // C의 분석이 끝나 대기 실행이 생기면 C를 색인한 뒤 가장 오래된 A의 실행을 선점하고, 그 후보에 C의 문단이 든다.
        assertTrue(worker.runOne());
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("completed","2"),run(ja,"status","candidates"));
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
        assertEquals(List.of("completed","2"),run(jc,"status","candidates"));
    }
    @Test void aRunningOrRerequestedAnalysisHoldsTheClaimUntilItEndsEvenInFailure() throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한")),c=note("C",topic("데이터베이스"),body("개요","독점","상한"));
        UUID ja=submit(a);assertTrue(worker.runOne());
        UUID jc=submit(c);var held=work.claim();assertEquals(jc,held.id());
        // 실행 중인 분석(살아 있는 lease)이 있다. A를 나누지만 임베딩은 보류한다.
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("queued","pending"),List.of(run(ja,"status").getFirst(),index(a,"status").getFirst()));
        // 표시가 끊긴 실행 중 분석은 임베딩을 막지 않지만, 분석 worker가 다시 돌리므로 선점은 기다린다.
        jdbc.update("update analysis_job set lease_until=clock_timestamp()-interval '1 second' where id=?",jc);
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("queued","ready"),List.of(run(ja,"status").getFirst(),index(a,"status").getFirst()));
        assertFalse(analogyWorker.runOne());assertEquals("queued",run(ja,"status").getFirst());
        jdbc.update("update analysis_job set lease_until=clock_timestamp()+interval '60 seconds' where id=?",jc);
        // 분석이 실패로 끝나면 남은 대기 실행을 선점한다(이어 실행 표시가 있는 동안은 기다린다).
        work.fail(held,"UNAVAILABLE");
        jdbc.update("update note set analysis_rerequested=true where id=?",c);
        assertFalse(analogyWorker.runOne());assertEquals("queued",run(ja,"status").getFirst());
        jdbc.update("update note set analysis_rerequested=false where id=?",c);
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("skipped","NO_CANDIDATES"),run(ja,"status","reason"));
    }
    @Test void anotherAccountsAnalysisDoesNotHoldTheClaim() throws Exception {
        UUID a=pair("독점","상한");
        UUID job=submit(a);assertTrue(worker.runOne());
        UUID other=foreign("/api/notes",Map.of("title","W","body","다른 노트"));
        UUID waiting=UUID.fromString(json(call("POST","/api/notes/"+other+"/analysis",null,otherBearer).andExpect(status().isAccepted())).path("id").asString());
        assertTrue(analogyWorker.runOne());
        assertEquals(List.of("completed","1"),run(job,"status","cards"));
        var held=work.claim();assertEquals(waiting,held.id());work.fail(held,"CANCELLED");
    }

    // ---- 시간 초과로 카드 없이 끝난 실행은 한 번 대기로 되돌린다(docs #85)

    @Test void aRunThatTimedOutWithoutCardsGoesBackToTheQueueOnceAndClosesTheSecondTime() throws Exception {
        UUID a=pair("독점");
        UUID b=jdbc.queryForObject("select id from note where user_id=? and title='B' order by created_at desc limit 1",UUID.class,userId);
        UUID job=submit(a);assertTrue(worker.runOne());
        int general=jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key not like 'analogy:%'",Integer.class,job);
        assertTrue(general>0);
        var queued=jdbc.queryForObject("select queued_at from analysis_analogy_run where job_id=?",java.sql.Timestamp.class,job).toInstant();
        var claimed=runs.claim();assertEquals(job,claimed.jobId());
        runs.reserveAttempt(claimed,"analogy:rank:x","ANALOGY_RANKINGS",stageRequest());
        jdbc.update("update analysis_analogy_run set requeues=1 where job_id=?",job);
        runs.finish(claimed,new AnalogyRunService.Finished("partial","TIMEOUT",2,4,1,List.of(),10L,20L,Instant.now(),Instant.now(),Map.of()));
        assertEquals(List.of("queued","null","null","null","null","0","0","0","0","null","null","0","1"),
                run(job,"status","reason","started_at","finished_at","lease_token","queries","candidates","attempts","cards","input_tokens","output_tokens","requeues","timeout_retries"));
        assertTrue(jdbc.queryForObject("select queued_at from analysis_analogy_run where job_id=?",java.sql.Timestamp.class,job).toInstant().isAfter(queued),"줄의 맨 뒤에 선다");
        assertEquals(0,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key like 'analogy:%'",Integer.class,job),"새 흐름의 단계 기록을 지운다");
        assertEquals(general,jdbc.queryForObject("select count(*) from analysis_stage where job_id=? and stage_key not like 'analogy:%'",Integer.class,job),"일반 분석의 단계 기록은 남는다");
        assertEquals("pending",json(call("GET","/api/recommendation-jobs/"+job,null).andExpect(status().isOk())).path("analogyStatus").asString());
        // 두 번째 시간 초과는 닫는다.
        claimed=runs.claim();assertEquals(job,claimed.jobId());
        runs.finish(claimed,new AnalogyRunService.Finished("partial","TIMEOUT",2,4,1,List.of(),null,null,Instant.now(),Instant.now(),Map.of()));
        assertEquals(List.of("partial","TIMEOUT","0","1"),run(job,"status","reason","cards","timeout_retries"));
        // 호출 하나의 시간 초과(흐름 시간이 남은 오류, failed)와 카드가 있는 시간 초과는 되돌리지 않는다.
        UUID failed=submit(a);assertTrue(worker.runOne());
        claimed=runs.claim();assertEquals(failed,claimed.jobId());
        runs.finish(claimed,new AnalogyRunService.Finished("failed","TIMEOUT",2,4,1,List.of(),null,null,Instant.now(),Instant.now(),Map.of()));
        assertEquals(List.of("failed","TIMEOUT","0"),run(failed,"status","reason","timeout_retries"));
        UUID carded=submit(a);assertTrue(worker.runOne());
        claimed=runs.claim();assertEquals(carded,claimed.jobId());
        var card=new AnalogyCard(new AnalogyCard.Side(a,0,List.of("독점 절"),"k",AiResponseValidator.hash("a")),new AnalogyCard.Side(b,0,List.of("독점 절"),"k",AiResponseValidator.hash("b")),
                "공통 발상","다른 점",0.9,List.of(new AnalogyCard.Item("가","나",0,1,"가",0,1,"나")));
        runs.finish(claimed,new AnalogyRunService.Finished("partial","TIMEOUT",2,4,1,List.of(card),null,null,Instant.now(),Instant.now(),
                Map.of(a,AiResponseValidator.hash(body(a)),b,AiResponseValidator.hash(body(b)))));
        assertEquals(List.of("partial","TIMEOUT","1","0"),run(carded,"status","reason","cards","timeout_retries"));
        verify(analogyResults).publish(argThat(w->w.id().equals(carded)),any());
    }
    @Test void aStaleOrLostRunThatTimedOutIsNotRequeued() throws Exception {
        UUID a=pair("독점");
        UUID job=submit(a);assertTrue(worker.runOne());
        var claimed=runs.claim();
        call("PUT","/api/notes/"+a,mapper.writeValueAsString(Map.of("title","A","body",body("개요","독점","상한"),"version",0))).andExpect(status().isOk());
        runs.finish(claimed,new AnalogyRunService.Finished("partial","TIMEOUT",1,1,1,List.of(),null,null,Instant.now(),Instant.now(),Map.of()));
        assertEquals(List.of("partial","SUPERSEDED","0"),run(job,"status","reason","timeout_retries"));
        UUID lost=submit(a);assertTrue(worker.runOne());
        var stale=runs.claim();
        jdbc.update("update analysis_analogy_run set lease_until=clock_timestamp()-interval '1 second' where job_id=?",lost);
        var timedOut=new AnalogyRunService.Finished("partial","TIMEOUT",1,1,1,List.of(),null,null,Instant.now(),Instant.now(),Map.of());
        assertThrows(AnalogyRunService.LeaseLostException.class,()->runs.finish(stale,timedOut));
        assertEquals(List.of("running","0"),run(lost,"status","timeout_retries"));
    }

    // ---- 순위 요청의 구조 요약(#260): 설정이 꺼진 기본값. 켜진 경우는 AnalogyRankSummaryIntegrationTest

    @Test void 꺼짐_후보에_요약_행이_있어도_순위_요청의_후보_글은_원문_앞_700자이고_질의_문단의_요약은_저장된다() throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));
        UUID b=note("B",topic("운영체제"),RankSummarySupport.longBody("개요","독점","상한")),c=note("C",topic("데이터베이스"),RankSummarySupport.longBody("개요","독점","상한"));
        drainIdle();
        var candidates=jdbc.queryForList("select id from note_paragraph where note_id in (?,?)",UUID.class,b,c);
        assertEquals(4,candidates.size());
        for(UUID paragraph:candidates) RankSummarySupport.seedSummary(jdbc,userId,paragraph,"독점 구조 요약 "+paragraph);
        server.paths.clear();server.requests.clear();
        UUID job=submit(a);run(job);
        var requests=RankSummarySupport.rankingRequests(server.requests);
        assertFalse(requests.isEmpty());
        int sent=0;
        for(JsonNode request:requests) for(JsonNode query:request.path("queries")) {
            assertEquals(RankSummarySupport.paragraphBody(jdbc,query.path("paragraphId").asString()),query.path("text").asString(),"질의 문단은 늘 원문");
            assertFalse(query.path("candidates").isEmpty());
            for(JsonNode candidate:query.path("candidates")) {
                String original=RankSummarySupport.paragraphBody(jdbc,candidate.path("candidateId").asString());
                assertTrue(original.length()>700,"원문이 700자를 넘어야 자름을 가린다");
                assertEquals(com.example.capstone.analysis.client.AnalogyText.cut(original,700),candidate.path("text").asString());
                assertFalse(candidate.path("text").asString().contains("구조 요약"));sent++;
            }
        }
        assertTrue(sent>0);
        // 질의 문단(A)의 요약은 설정과 상관없이 저장된다: stage, 키, 값 모양, other_note_id·vectors 없음.
        var own=jdbc.queryForList("select id from note_paragraph where note_id=? order by ordinal",UUID.class,a);
        assertEquals(2,own.size());
        for(UUID paragraph:own) {
            String sha=jdbc.queryForObject("select text_sha256 from note_paragraph where id=?",String.class,paragraph);
            var row=jdbc.queryForMap("select note_id,other_note_id,stage,value::text value,vectors from analogy_memo where user_id=? and input_sha256=?",userId,RankSummarySupport.summaryKey(a,sha));
            assertEquals("summary",row.get("stage"));assertEquals(a,row.get("note_id"));assertNull(row.get("other_note_id"));assertNull(row.get("vectors"));
            JsonNode value=mapper.readTree((String)row.get("value"));
            assertEquals(List.of("summary"),value.propertyNames().stream().toList());
            assertEquals(RankSummarySupport.paragraphBody(jdbc,paragraph.toString()).contains("독점")?"독점":"상한",value.path("summary").asString());
        }
    }

    @Test void 꺼짐_순위_보관_키는_요약을_쓰기_전_식과_같고_요약_행에_좌우되지_않는다() throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요","독점","상한"));
        UUID b=note("B",topic("운영체제"),RankSummarySupport.longBody("개요","독점","상한")),c=note("C",topic("데이터베이스"),RankSummarySupport.longBody("개요","독점","상한"));
        drainIdle();
        for(UUID paragraph:jdbc.queryForList("select id from note_paragraph where note_id in (?,?)",UUID.class,b,c)) RankSummarySupport.seedSummary(jdbc,userId,paragraph,"독점 구조 요약");
        server.paths.clear();server.requests.clear();
        UUID job=submit(a);run(job);
        var expected=new HashSet<String>();
        for(JsonNode request:RankSummarySupport.rankingRequests(server.requests)) for(JsonNode query:request.path("queries"))
            expected.add(RankSummarySupport.preSummaryRankingKey(mapper,jdbc,analogyProperties.rankProfile(),request,query));
        assertEquals(2,expected.size());
        assertEquals(expected,new HashSet<>(jdbc.queryForList("select input_sha256 from analogy_memo where user_id=? and stage='ranking'",String.class,userId)));
    }

    // ---- helpers

    /** 단계 기록을 남길 수 있는 가장 작은 요청(context의 stageExecutionId만). */
    private JsonNode stageRequest() {
        var request=mapper.createObjectNode();request.putObject("context").put("stageExecutionId",UUID.randomUUID().toString());return request;
    }
    private List<String> index(UUID note,String... columns) {
        var row=jdbc.queryForMap("select * from note_paragraph_index where note_id=?",note);
        var out=new ArrayList<String>();for(String column:columns) out.add(String.valueOf(row.get(column)));return out;
    }
    /**
     * 실행 앞 색인이 그 노트를 나눈 뒤 문단 임베딩을 상한까지 실패하게 한다. 실패한 걸음마다 차례가 돌아오므로 차례 수가 실패 수다.
     * 그 뒤 worker는 기다리지 않고 선점해 흐름의 1단계가 그 노트를 임베딩한다.
     */
    private void giveUpIndexingAhead(UUID note) {
        server.analogy.failureFor=(path,request)->path.equals("/embeddings")?"garbage":null;
        for(int i=0;i<analogyProperties.attempts();i++) assertTrue(analogyWorker.runOne());
        server.analogy.failureFor=null;
        assertEquals(List.of("pending",String.valueOf(analogyProperties.attempts())),index(note,"status","attempts"));
    }
    private void flag(boolean enabled,String audience) { jdbc.update("update feature_flag set enabled=?,audience=? where key='analogy'",enabled,audience); }
    private UUID submit(UUID note) throws Exception { return UUID.fromString(json(call("POST","/api/notes/"+note+"/analysis",null).andExpect(status().isAccepted())).path("id").asString()); }
    /** 분석 worker로 작업을 완료하고(일반 결과 게시), 추천 worker로 대기 중인 추천 실행을 모두 돌린다. */
    private void run(UUID job) {
        assertTrue(worker.runOne());
        assertEquals("succeeded",jdbc.queryForObject("select status from analysis_job where id=?",String.class,job),
                ()->jdbc.queryForObject("select coalesce(failure_code,lifecycle_state) from analysis_job where id=?",String.class,job));
        for(int i=0;i<10 && analogyWorker.runOne();i++) { }
    }
    private UUID foreign(String path,Map<String,?> body) throws Exception {
        return UUID.fromString(json(call("POST",path,mapper.writeValueAsString(body),otherBearer).andExpect(status().isCreated())).path("id").asString());
    }
    private void drainIdle() { for(int i=0;i<100 && worker.runOne();i++) { } }
    private int count(String table,UUID user) { return jdbc.queryForObject("select count(*) from "+table+" where user_id=?",Integer.class,user); }
    /** 추천용 임베딩 요청 수(기존 그래프 흐름의 한 글자 개념 이름 임베딩은 세지 않는다). */
    private long embeddings() { return server.requests.stream().filter(r->r.has("expectedDimensions") && r.path("items").valueStream().anyMatch(i->i.path("text").asString().length()>1)).count(); }
    private long count(String path) { return server.paths.stream().filter(path::equals).count(); }
    private String body(UUID note) { return jdbc.queryForObject("select body from note where id=?",String.class,note); }
    private List<String> run(UUID job,String... columns) {
        var row=jdbc.queryForMap("select *,(extract(epoch from finished_at-started_at)*1000)::bigint \"durationMs\" from analysis_analogy_run where job_id=?",job);
        var out=new ArrayList<String>();for(String column:columns) out.add(String.valueOf(row.get(column)));return out;
    }
    @SuppressWarnings("unchecked")
    private List<AnalogyCard> published(UUID job) {
        ArgumentCaptor<List<AnalogyCard>> cards=ArgumentCaptor.forClass(List.class);ArgumentCaptor<Work> work=ArgumentCaptor.forClass(Work.class);
        verify(analogyResults,atLeastOnce()).publish(work.capture(),cards.capture());
        for(int i=work.getAllValues().size()-1;i>=0;i--) if(work.getAllValues().get(i).id().equals(job)) return cards.getAllValues().get(i);
        return fail("publish not called for "+job);
    }
    private Set<String> paragraphs(UUID... notes) {
        var out=new HashSet<String>();for(UUID note:notes) out.addAll(jdbc.queryForList("select id::text from note_paragraph where note_id=?",String.class,note));return out;
    }
    private Set<String> rankedCandidates() {
        var out=new HashSet<String>();
        for(JsonNode request:server.requests) for(var query:request.path("queries")) for(var candidate:query.path("candidates")) out.add(candidate.path("candidateId").asString());
        return out;
    }
    /** 두 주제에 같은 표지 단어의 절을 가진 노트 A·B를 만들고 색인을 채운 뒤 A를 준다. */
    private UUID pair(String... markers) throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요",markers));note("B",topic("운영체제"),body("개요",markers));
        drainIdle();server.paths.clear();server.requests.clear();
        return a;
    }
    private UUID distinctCounterparts(String... markers) throws Exception {
        UUID a=note("A",topic("네트워크"),body("개요",markers)),os=topic("운영체제");
        for(String marker:markers) note("B-"+marker,os,body("개요",marker));
        drainIdle();server.paths.clear();server.requests.clear();
        return a;
    }
    static String body(String head,String... markers) {
        var out=new StringBuilder(head);for(String marker:markers) out.append(section(marker));return out.append("\n").toString();
    }
    static String section(String marker) {
        return "\n\n## "+marker+" 절\n\n첫째 줄은 "+marker+"에 관한 시험 설명이다. 여러 쪽이 같은 자원을 함께 쓰는 상황을 적어 둔다.\n"
                +"둘째 줄은 "+marker+"을 다루는 방법을 적는다. 한쪽이 오래 쓰지 못하게 차례를 다시 정하는 규칙을 길게 풀어 쓴다.";
    }
}
