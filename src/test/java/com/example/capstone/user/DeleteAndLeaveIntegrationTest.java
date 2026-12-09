package com.example.capstone.user;

import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiHttpClient;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.config.AiPipelineConfiguration;
import com.example.capstone.analysis.config.ExternalKnowledgeProperties;
import com.example.capstone.analysis.repository.ExternalKnowledgeRepository;
import com.example.capstone.analysis.repository.RecommendationRepository;
import com.example.capstone.analysis.service.ExternalKnowledgeService;
import com.example.capstone.analysis.support.ScriptedAiServer;
import com.example.capstone.analysis.worker.AnalysisPipeline;
import com.example.capstone.analysis.worker.AnalysisPipeline.PipelineOutput;
import com.example.capstone.analysis.worker.AnalysisPipeline.Work;
import com.example.capstone.analysis.worker.AnalysisWorker;
import com.example.capstone.mcp.McpIntegrationSupport;
import com.example.capstone.user.domain.AppUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 근거로 쓰인 노트의 삭제, 연결 끊기, 탈퇴(#217, rules.md "삭제와 탈퇴"). 임시 DB에서 실제로 지운다.
 * 두 사용자를 두고, A의 삭제 뒤 B의 행이 사용자를 가리키는 모든 표에서 수와 내용 그대로인지 표마다 견준다.
 * 표 목록은 정보 스키마에서 찾으므로 사용자를 가리키는 새 표가 생기면 그 표도 함께 검사된다.
 */
@SpringBootTest(properties={"capstone.developer.emails=dev@example.com","capstone.ai.execution.readiness-cache=0s","capstone.ai.enabled=true",
        "capstone.ai.execution.budget-microunits=1000","capstone.ai.execution.currency=KRW","capstone.ai.execution.required-profiles=fixture",
        "capstone.ai.execution.worker-enabled=false","capstone.mcp.enabled=true","capstone.mcp.oauth.enabled=true","capstone.mcp.oauth.public-url=http://localhost"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Testcontainers
@Import(DeleteAndLeaveIntegrationTest.PipelineConfig.class)
class DeleteAndLeaveIntegrationTest extends McpIntegrationSupport {
    @Container @ServiceConnection static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:16.15");
    static final ScriptedAiServer server=server();
    static ScriptedAiServer server() { try { return new ScriptedAiServer("synthetic-token-only",2097152); } catch(Exception e) { throw new IllegalStateException(e); } }
    static final AtomicReference<Function<Work,PipelineOutput>> action=new AtomicReference<>();
    @TestConfiguration static class PipelineConfig { @Bean @Primary AnalysisPipeline pipeline() { return work->action.get().apply(work); } }
    @DynamicPropertySource static void ai(DynamicPropertyRegistry p) {
        p.add("capstone.ai.client.base-url",()->server.baseUri().toString());p.add("capstone.ai.client.service-token",()->"synthetic-token-only");
    }
    static final String MCP_RESOURCE="http://localhost/api/mcp";
    @Autowired AnalysisWorker worker;
    @Autowired ExternalKnowledgeRepository externalKnowledgeRepository;
    @Autowired RecommendationRepository recommendationRepository;
    @Autowired AiHttpClient aiHttpClient;
    @Autowired AiPipelineConfiguration aiPipelineConfiguration;
    @Autowired TransactionTemplate transactionTemplate;

    @BeforeEach void graph() { jdbc.update("update feature_flag set enabled=true where key='graph_v2'"); }

    @Test void 근거로_쓰인_노트를_지우면_답한_추천은_근거_소실로_남고_답하지_않은_추천은_거두며_작업은_끝난다() throws Exception {
        String developer=tokens.issue(users.saveAndFlush(new AppUser("dev@example.com","개발자",Instant.now())).getId());
        Seed theirs=seed(otherId,otherBearer,"B");
        UUID a=noteAs(bearer,"재시도 정책","클라이언트는 응답 시간이 초과되면 요청을 재전송한다.");
        UUID b=noteAs(bearer,"멱등성","멱등한 연산은 여러 번 실행해도 결과가 같다.");
        UUID c=noteAs(bearer,"타임아웃","타임아웃은 기다림의 상한이다.");
        action.set(w->output(result(w,List.of(a,b),"답한 결론")));
        UUID answeredJob=analyze(a,bearer);
        answer(answeredJob,bearer,"understood");
        action.set(w->output(result(w,List.of(c,b),"답하지 않은 결론")));
        UUID openJob=analyze(c,bearer);
        assertThat(json(call("GET","/api/recommendations",null)).path("recommendations")).hasSize(1);
        // 지울 노트가 요청한, 아직 돌지 않은 작업
        ready();
        UUID waiting=UUID.fromString(json(call("POST","/api/notes/"+b+"/recommendation-jobs",null).andExpect(status().isAccepted())).path("id").asString());
        assertThat(lifecycle(waiting)).isEqualTo("queued");
        call("GET","/api/developer/analysis-jobs/"+waiting,null,developer).andExpect(status().isOk());
        Map<String,String> otherRows=rows(otherId),otherViews=views(otherBearer),ownRows=rows(userId);

        // 다른 사용자의 노트 id는 없는 노트와 같고 아무것도 바뀌지 않는다
        call("DELETE","/api/notes/"+theirs.notes().getFirst(),null).andExpect(status().isNotFound());
        call("DELETE","/api/notes/"+UUID.randomUUID(),null).andExpect(status().isNotFound());
        assertThat(rows(otherId)).isEqualTo(otherRows);
        assertThat(rows(userId)).isEqualTo(ownRows);

        call("DELETE","/api/notes/"+b,null).andExpect(status().isNoContent());

        call("GET","/api/notes/"+b,null).andExpect(status().isNotFound());
        // 답하지 않은 추천은 조용히 거둔다
        assertThat(json(call("GET","/api/recommendations",null)).path("recommendations")).isEmpty();
        // 답한 추천은 지우지 않고 근거 소실로 센다. 근거 노트가 없어 그리지는 않는다
        JsonNode graph=json(call("GET","/api/graph/bridges",null).andExpect(status().isOk()));
        assertThat(graph.path("summary").path("evidenceLost").asInt()).isEqualTo(1);
        assertThat(graph.path("summary").path("understood").asInt()).isZero();
        assertThat(graph.path("bridges")).isEmpty();
        assertThat(count("select count(*) from analysis_review_event where user_id=?",userId)).isEqualTo(1);
        assertThat(count("select count(*) from recommendation_feedback where user_id=?",userId)).isEqualTo(1);
        assertThat(count("select count(*) from analysis_result where user_id=? and freshness='evidence_lost'",userId)).isEqualTo(2);
        // 작업 행은 남고, 지운 노트가 요청한 대기 작업은 끝나 worker가 받지 않는다
        assertThat(count("select count(*) from analysis_job where id in (?,?,?)",answeredJob,openJob,waiting)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select status||':'||lifecycle_state||':'||failure_code||':'||note_id from analysis_job where id=?",String.class,waiting))
                .isEqualTo("failed:superseded:STALE_INPUT:"+b);
        assertThat(worker.runOne()).isFalse();
        // 지운 노트의 추천 작업 조회와 개발자 API는 지금처럼 없는 작업이다. 남은 노트의 작업은 그대로 보인다
        call("GET","/api/recommendation-jobs/"+waiting,null).andExpect(status().isNotFound());
        call("GET","/api/recommendation-jobs/"+answeredJob,null).andExpect(status().isOk());
        call("GET","/api/developer/analysis-jobs/"+waiting,null,developer).andExpect(status().isNotFound());
        call("GET","/api/developer/analysis-jobs/"+answeredJob,null,developer).andExpect(status().isOk());
        List<String> listed=new ArrayList<>();
        json(call("GET","/api/developer/analysis-jobs?limit=100",null,developer).andExpect(status().isOk())).path("jobs").forEach(j->listed.add(j.path("id").asString()));
        assertThat(listed).contains(answeredJob.toString(),openJob.toString()).doesNotContain(waiting.toString());
        // 남은 노트는 다시 분석할 수 있다
        action.set(w->output());
        analyze(a,bearer);

        assertThat(rows(otherId)).isEqualTo(otherRows);
        assertThat(views(otherBearer)).isEqualTo(otherViews);
    }

    @Test void 근거_노트를_지우면_그_문장이_외부_AI로_나가지_않고_남는_작업_행에서도_글이_빠진다() throws Exception {
        UUID a=noteAs(bearer,"재시도 정책","클라이언트는 응답 시간이 초과되면 요청을 재전송한다.");
        UUID b=noteAs(bearer,"멱등성","멱등한 연산은 여러 번 실행해도 결과가 같다.");
        action.set(w->output(result(w,List.of(a,b),"외부 지식을 기다리는 결론")));
        UUID job=analyze(a,bearer);
        UUID result=jdbc.queryForObject("select id from analysis_result where job_id=?",UUID.class,job);
        UUID snapshot=jdbc.queryForObject("select id from analysis_snapshot where job_id=? and original_note_id=?",UUID.class,job,b);
        // 외부 지식 대기열에 들어간 카드와, 지울 노트의 스냅숏에서 나온 그래프 항목·사실
        transactionTemplate.executeWithoutResult(status->externalKnowledgeRepository.enqueue(userId,result));
        jdbc.update("""
            insert into analysis_graph_item(id,user_id,job_id,snapshot_id,kind,external_ref,value)
            values(gen_random_uuid(),?,?,?,'relation','r1',jsonb_build_object('evidence',jsonb_build_array(jsonb_build_object('quote','멱등한 연산'))))
            """,userId,job,snapshot);
        jdbc.update("""
            insert into analysis_fact(id,user_id,job_id,snapshot_id,external_ref,kind,subject_key,profile_version,value,provenance,start_offset,end_offset,quote)
            values(gen_random_uuid(),?,?,?,'f1','stated_result','멱등성','fixture','{}'::jsonb,'{}'::jsonb,0,6,'멱등한 연산')
            """,userId,job,snapshot);
        assertThat(count("select count(*) from recommendation_external_knowledge where result_id=? and status='pending'",result)).isEqualTo(1);
        Map<String,String> otherRows=rows(otherId);

        call("DELETE","/api/notes/"+b,null).andExpect(status().isNoContent());

        assertThat(count("select count(*) from recommendation_external_knowledge where result_id=?",result)).isZero();
        var external=new ExternalKnowledgeService(new ExternalKnowledgeProperties(true,"fixture",3),externalKnowledgeRepository,recommendationRepository,
                aiHttpClient,aiPipelineConfiguration,mapper,transactionTemplate);
        assertThat(aiHttpClient.configured()).isTrue();
        server.clearRequests();
        assertThat(external.runOne()).isFalse();
        assertThatThrownBy(()->server.takeRequest(Duration.ofMillis(200))).isInstanceOf(IllegalStateException.class);
        // 스냅숏 본문은 비우고 그 스냅숏의 그래프 항목·사실은 지운다. 제목과 결과 근거의 인용 문장은 근거 소실 표시에 남는다
        assertThat(jdbc.queryForObject("select body from analysis_snapshot where id=?",String.class,snapshot)).isEmpty();
        assertThat(jdbc.queryForObject("select title from analysis_snapshot where id=?",String.class,snapshot)).isEqualTo("멱등성");
        assertThat(count("select count(*) from analysis_graph_item where snapshot_id=?",snapshot)).isZero();
        assertThat(count("select count(*) from analysis_fact where snapshot_id=?",snapshot)).isZero();
        assertThat(count("select count(*) from analysis_result_evidence where result_id=? and snapshot_id=?",result,snapshot)).isEqualTo(1);
        // 남은 노트의 스냅숏은 그대로다
        assertThat(jdbc.queryForObject("select body from analysis_snapshot where job_id=? and original_note_id=?",String.class,job,a))
                .isEqualTo("클라이언트는 응답 시간이 초과되면 요청을 재전송한다.");
        assertThat(rows(otherId)).isEqualTo(otherRows);
    }

    @Test void 연결을_끊으면_keep은_노트를_남기고_delete는_노트를_삭제_규칙대로_지운다() throws Exception {
        seed(otherId,otherBearer,"B");
        UUID otherLink=jdbc.queryForObject("select id from note_link where user_id=?",UUID.class,otherId);
        UUID kept=noteAs(bearer,"남길 노트","연결에서 온 노트를 남긴다.");
        UUID first=noteAs(bearer,"지울 노트","연결에서 온 노트를 지운다.");
        UUID second=noteAs(bearer,"함께 지울 노트","같은 연결의 다른 노트다.");
        UUID own=noteAs(bearer,"직접 쓴 노트","직접 쓴 노트는 연결을 끊어도 남는다.");
        UUID keepLink=link(userId,"남길 폴더"),deleteLink=link(userId,"지울 폴더");
        linkNote(kept,keepLink,"남길/노트.md");linkNote(first,deleteLink,"지울/노트.md");linkNote(second,deleteLink,"지울/다른 노트.md");
        action.set(w->output(result(w,List.of(first,own),"연결 노트의 결론")));
        UUID job=analyze(first,bearer);
        answer(job,bearer,"understood");
        UUID analogy=analogyCard(job,first,own);
        Map<String,String> otherRows=rows(otherId),otherViews=views(otherBearer),ownRows=rows(userId);

        // 입력 검증이 연결 소유 확인보다 먼저다. 어느 쪽이든 아무것도 바뀌지 않는다
        call("DELETE","/api/note-links/"+deleteLink,null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED")).andExpect(jsonPath("$.error.details.fields[0].field").value("notes"));
        call("DELETE","/api/note-links/"+deleteLink+"?notes=remove",null).andExpect(status().isBadRequest());
        call("DELETE","/api/note-links/"+otherLink+"?notes=all",null).andExpect(status().isBadRequest());
        call("DELETE","/api/note-links/"+otherLink+"?notes=delete",null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        call("DELETE","/api/note-links/"+otherLink+"?notes=keep",null).andExpect(status().isNotFound());
        call("DELETE","/api/note-links/"+UUID.randomUUID()+"?notes=delete",null).andExpect(status().isNotFound());
        assertThat(rows(otherId)).isEqualTo(otherRows);
        assertThat(rows(userId)).isEqualTo(ownRows);

        call("DELETE","/api/note-links/"+keepLink+"?notes=keep",null).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("select source||':'||(link_id is null)||':'||external_path from note where id=?",String.class,kept))
                .isEqualTo("folder:true:남길/노트.md");
        call("GET","/api/notes/"+kept,null).andExpect(status().isOk());
        assertThat(count("select count(*) from note_link where id=?",keepLink)).isZero();

        call("DELETE","/api/note-links/"+deleteLink+"?notes=delete",null).andExpect(status().isNoContent());
        call("GET","/api/notes/"+first,null).andExpect(status().isNotFound());
        call("GET","/api/notes/"+second,null).andExpect(status().isNotFound());
        call("GET","/api/notes/"+own,null).andExpect(status().isOk());
        call("GET","/api/notes/"+kept,null).andExpect(status().isOk());
        assertThat(count("select count(*) from note_link where user_id=?",userId)).isZero();
        // 노트 삭제와 같은 규칙: 답한 추천은 근거 소실로 남고, 지운 노트가 요청한 작업의 비슷한 개념 카드는 지운다
        assertThat(json(call("GET","/api/graph/bridges",null)).path("summary").path("evidenceLost").asInt()).isEqualTo(1);
        assertThat(count("select count(*) from analysis_review_event where user_id=?",userId)).isEqualTo(1);
        assertThat(count("select count(*) from analysis_job where id=?",job)).isEqualTo(1);
        assertThat(count("select count(*) from analysis_result where id=?",analogy)).isZero();
        assertThat(count("select count(*) from analysis_analogy where result_id=?",analogy)).isZero();
        call("DELETE","/api/note-links/"+deleteLink+"?notes=delete",null).andExpect(status().isNotFound());

        assertThat(rows(otherId)).isEqualTo(otherRows);
        assertThat(views(otherBearer)).isEqualTo(otherViews);
    }

    @Test void 탈퇴는_확인_문구가_맞을_때만_계정과_모든_자료를_지우고_그_토큰은_401이다() throws Exception {
        seed(userId,bearer,"A");
        seed(otherId,otherBearer,"B");
        jdbc.update("update feature_flag set updated_by=? where key='folder_link'",userId);
        String mine=tokens.issueMcp(userId,MCP_RESOURCE,"capstone:read capstone:write","client-A");
        String theirsMcp=tokens.issueMcp(otherId,MCP_RESOURCE,"capstone:read","client-B");
        rpc(mine,"tools/list",Map.of());
        Map<String,String> otherRows=rows(otherId),otherViews=views(otherBearer),ownRows=rows(userId);
        // 자료는 사용자를 가리키는 모든 표에 있다(빈 표를 견주어 통과하지 않게)
        assertThat(ownRows).allSatisfy((table,value)->assertThat(value).as(table).doesNotStartWith("0:"));
        assertThat(otherRows).allSatisfy((table,value)->{ if(!table.equals("feature_flag")) assertThat(value).as(table).doesNotStartWith("0:"); });

        for(String body:new String[]{"{\"confirm\":\"계정삭제\"}","{\"confirm\":\"계정 삭제함\"}","{\"confirm\":null}","{}","{\"confirm\":\"\"}"}) {
            call("POST","/api/account/delete",body).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.error.details.fields[0].field").value("confirm"))
                    .andExpect(jsonPath("$.error.details.fields[0].reason").value("invalid"));
        }
        call("POST","/api/account/delete",null).andExpect(status().isBadRequest());
        assertThat(rows(userId)).isEqualTo(ownRows);
        assertThat(rows(otherId)).isEqualTo(otherRows);
        call("GET","/api/notes",null).andExpect(status().isOk());

        // 앞뒤 공백을 지우고 NFC로 맞춘 뒤 견준다(분해형 한글도 받는다)
        String typed=" "+Normalizer.normalize("계정 삭제",Normalizer.Form.NFD)+"\n";
        call("POST","/api/account/delete",mapper.writeValueAsString(Map.of("confirm",typed))).andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.SET_COOKIE,org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("CAPSTONE_REFRESH="),org.hamcrest.Matchers.containsString("Max-Age=0"))));

        // 사용자를 가리키는 모든 표(user_id 열과 app_user FK)에 A의 행이 없다
        List<String> checked=new ArrayList<>();
        for(Map.Entry<String,String> column:userColumns().entrySet()) {
            String table=column.getKey().split("\\.")[0],name=column.getValue();
            assertThat(count("select count(*) from "+table+" where "+name+"=?",userId)).as(column.getKey()).isZero();
            checked.add(column.getKey());
        }
        assertThat(checked).contains("note.user_id","analysis_review_event.user_id","source_file.user_id","note_link.user_id",
                "mcp_refresh_token.user_id","feature_flag.updated_by","analysis_job.user_id","conversion_page_usage.user_id");
        assertThat(count("select count(*) from app_user where id=?",userId)).isZero();
        assertThat(jdbc.queryForObject("select updated_by is null from feature_flag where key='folder_link'",Boolean.class)).isTrue();

        // 이미 발급된 액세스 토큰과 MCP 토큰은 401이다
        call("GET","/api/notes",null).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        call("POST","/api/account/delete","{\"confirm\":\"계정 삭제\"}").andExpect(status().isUnauthorized());
        mcpRaw(mine,Map.of("jsonrpc","2.0","id",1,"method","tools/list","params",Map.of())).andExpect(status().isUnauthorized());

        // B는 그대로이고 그 토큰도 그대로 쓴다
        assertThat(rows(otherId)).isEqualTo(otherRows);
        assertThat(views(otherBearer)).isEqualTo(otherViews);
        rpc(theirsMcp,"tools/list",Map.of());
    }

    @Test void 다른_사용자가_탈퇴해도_남은_계정의_응답은_글자_그대로_같다() throws Exception {
        seed(otherId,otherBearer,"B");
        Map<String,String> before=views(otherBearer);
        call("POST","/api/account/delete","{\"confirm\":\"계정 삭제\"}").andExpect(status().isNoContent());
        assertThat(views(otherBearer)).isEqualTo(before);
    }

    // ---- 자료 ----

    record Seed(List<UUID> notes,UUID job) {}

    /** 사용자를 가리키는 표마다 행을 하나 이상 만든다. 분석은 실제 worker로 돌리고, 나머지는 SQL로 넣는다. */
    private Seed seed(UUID user,String token,String tag) throws Exception {
        // 시험끼리 DB를 함께 쓰므로 전역 유일 값(해시, 클라이언트 id)에는 사용자 id를 섞는다.
        String key=tag+"-"+user;
        UUID topic=UUID.fromString(json(call("POST","/api/topics",mapper.writeValueAsString(Map.of("name","주제 "+tag)),token).andExpect(status().isCreated())).path("id").asString());
        UUID n1=noteAs(token,"첫 노트 "+tag,"첫 노트의 근거 문장 "+tag+"이다.",topic),n2=noteAs(token,"둘째 노트 "+tag,"둘째 노트의 근거 문장 "+tag+"이다.",null);
        action.set(w->output(result(w,List.of(n1,n2),"결론 "+tag)));
        UUID job=analyze(n1,token);
        answer(job,token,"understood");
        UUID snapshot=jdbc.queryForObject("select id from analysis_snapshot where job_id=? and original_note_id=?",UUID.class,job,n1);
        UUID result=jdbc.queryForObject("select id from analysis_result where job_id=? and kind<>'analogy' limit 1",UUID.class,job);
        jdbc.update("insert into analysis_stage(id,user_id,job_id,stage_key,operation,request_sha256,response,attempts,duration_ms) values(gen_random_uuid(),?,?,'fixture','fixture',?,'{}'::jsonb,1,1)",user,job,hex("stage"+key));
        UUID fact=UUID.randomUUID();
        jdbc.update("insert into analysis_fact(id,user_id,job_id,snapshot_id,external_ref,kind,subject_key,profile_version,value,provenance,start_offset,end_offset,quote) values(?,?,?,?,'f1','fixture','s','fixture','{}'::jsonb,'{}'::jsonb,0,1,'첫')",fact,user,job,snapshot);
        jdbc.update("insert into analysis_graph_item(id,user_id,job_id,snapshot_id,kind,external_ref,value) values(gen_random_uuid(),?,?,?,'evidence','g1','{}'::jsonb)",user,job,snapshot);
        UUID derived=copyResult(result,"derivation");
        jdbc.update("update analysis_result set derivation_status='held' where id=?",derived);
        jdbc.update("insert into analysis_dependency(user_id,result_id,depends_on_id,job_id) values(?,?,?,?)",user,derived,result,job);
        jdbc.update("insert into recommendation_external_knowledge(user_id,result_id,status) values(?,?,'none')",user,result);
        analogyCard(job,n1,n2);
        linkCard(job,n1,n2);
        jdbc.update("insert into analysis_analogy_run(job_id,user_id,status,reason,started_at,finished_at) values(?,?,'skipped','FIXTURE',now(),now())",job,user);
        jdbc.update("insert into analogy_memo(user_id,note_id,stage,input_sha256,value) values(?,?,'ranking',?,'{}'::jsonb)",user,n1,hex("memo"+key));
        jdbc.update("insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status) values(?,?,0,?,'p','e','ready')",n1,user,hex("index"+key));
        jdbc.update("insert into note_paragraph(id,user_id,note_id,ordinal,heading_path,position_key,start_offset,end_offset,start_line,end_line,body,text_sha256) values(gen_random_uuid(),?,?,0,'[]'::jsonb,'k',0,1,1,1,'첫',?)",user,n1,hex("paragraph"+key));
        jdbc.update("insert into analysis_link_run(job_id,user_id,status,reason,started_at,finished_at) values(?,?,'skipped','FIXTURE',now(),now())",job,user);
        jdbc.update("insert into analysis_link_call(user_id,job_id) values(?,?)",user,job);
        jdbc.update("insert into note_link_sentence_index(note_id,user_id,note_version,body_sha256,sentence_profile,embedding_profile,status) values(?,?,0,?,'s','e','ready')",n1,user,hex("link-index"+key));
        jdbc.update("insert into note_link_sentence(id,user_id,note_id,ordinal,keyword,aliases,text,start_offset,end_offset,quote,terms,text_sha256) values(gen_random_uuid(),?,?,0,'첫','[]'::jsonb,'첫',0,1,'첫','[]'::jsonb,?)",user,n1,hex("link-sentence"+key));
        jdbc.update("insert into reminder_dismissal(user_id,keyword_key) values(?,?)",user,"키워드 "+tag);
        jdbc.update("insert into reminder_event(id,user_id,note_id,source_note_id,keyword_key,type) values(gen_random_uuid(),?,?,?,'키워드','opened')",user,n1,n2);
        jdbc.update("insert into reminder_sense_decision(user_id,note_id,keyword_key,source_note_id,sentence_sha256,prompt_version,model,sense,explains) values(?,?,'키워드',?,?,'reminder-sense-1','fixture',0.5,0.6)",user,n1,n2,hex("sense"+key));
        jdbc.update("insert into reminder_sense_run(user_id,note_id,job_id,status) values(?,?,?,'queued')",user,n1,job);
        UUID file=UUID.randomUUID(),conversion=UUID.randomUUID();
        jdbc.update("insert into source_file(id,user_id,object_key,media_type,content_sha256,byte_size,page_count) values(?,?,gen_random_uuid(),'application/pdf',?,10,1)",file,user,hex("file"+key));
        jdbc.update("insert into conversion_job(id,user_id,file_id,idempotency_key,status,engine_revision) values(?,?,?,?,'failed','fixture')",conversion,user,file,"convert-"+tag);
        jdbc.update("insert into conversion_confirmation(job_id,user_id,file_id,idempotency_key,request_sha256,note_id,original_note_id,result_revision,note_version,mapping_status,source_sha256,markdown_sha256,mappings) values(?,?,?,?,?,?,?,1,0,'verified',?,?,'[]'::jsonb)",
                conversion,user,file,"confirm-"+tag,hex("request"+key),n2,n2,hex("source"+key),hex("markdown"+key));
        jdbc.update("insert into conversion_submission(user_id,idempotency_key,file_id,job_id) values(?,?,?,?)",user,"submit-"+tag,file,conversion);
        jdbc.update("insert into conversion_page_usage(user_id,period,used_pages,reserved_pages) values(?,'2026-12-01',3,0)",user);
        // 초기 그래프 표(사용자 열이 없는 표는 개념·후보를 거쳐 사용자에 닿는다)
        jdbc.update("insert into relation_type(code,label) values('fixture_relation','시험용') on conflict do nothing");
        UUID c1=concept(user,"A"+tag),c2=concept(user,"B"+tag),c3=concept(user,"C"+tag);
        UUID span=UUID.randomUUID(),relation=UUID.randomUUID(),candidate=UUID.randomUUID();
        jdbc.update("insert into evidence_span(id,user_id,note_id,note_version,start_offset,end_offset,quote) values(?,?,?,0,0,1,'첫')",span,user,n1);
        jdbc.update("insert into relation(id,source_concept_id,target_concept_id,type_code,origin) values(?,?,?,'fixture_relation','extracted')",relation,c1,c2);
        jdbc.update("insert into relation_evidence(relation_id,evidence_span_id) values(?,?)",relation,span);
        jdbc.update("insert into concept_mention(concept_id,note_id,surface,start_offset,end_offset) values(?,?,'첫',0,1)",c1,n1);
        jdbc.update("insert into concept_merge(from_concept_id,from_label,into_concept_id,method) values(gen_random_uuid(),'옛 개념',?,'auto')",c1);
        jdbc.update("insert into candidate(id,user_id,source_concept_id,bridge_concept_id,target_concept_id,kind,summary) values(?,?,?,?,?,'candidate','시험 후보')",candidate,user,c1,c2,c3);
        jdbc.update("insert into candidate_step(candidate_id,step_order,from_concept_id,to_concept_id,relation_id,is_gap) values(?,1,?,?,?,false)",candidate,c1,c2,relation);
        jdbc.update("insert into candidate_claim(candidate_id,kind,sort_order,body,evidence_span_id) values(?,'premise',0,'전제',?)",candidate,span);
        jdbc.update("insert into verification_result(candidate_id,layer,step_order,outcome) values(?,1,1,'pass')",candidate);
        jdbc.update("insert into review(candidate_id,action,original) values(?,'reject','{}'::jsonb)",candidate);
        // 연결과 연결된 노트
        UUID folder=link(user,"폴더 "+tag);
        UUID linked=noteAs(token,"연결된 노트 "+tag,"바깥 파일의 본문 "+tag+"이다.");
        linkNote(linked,folder,"폴더/연결된 노트.md");
        // 로그인과 MCP
        jdbc.update("insert into refresh_token(user_id,family_id,token_hash,expires_at) values(?,gen_random_uuid(),?,now()+interval '1 day')",user,hex("refresh"+key));
        UUID grant=UUID.randomUUID();
        jdbc.update("insert into mcp_oauth_client(id,client_id,client_name,redirect_uris,created_at) values(gen_random_uuid(),?,'시험 클라이언트','[]',now())","client-"+key);
        jdbc.update("insert into mcp_oauth_grant(id,request_hash,client_id,redirect_uri,code_challenge,requested_scope,status,user_id,created_at,expires_at) values(?,?,?,'http://localhost/callback','challenge','capstone:read','EXCHANGED',?,now(),now()+interval '1 hour')",
                grant,hex("grant"+key),"client-"+key,user);
        jdbc.update("insert into mcp_refresh_token(id,user_id,client_id,grant_id,family_id,scope,token_hash,created_at,expires_at) values(gen_random_uuid(),?,?,?,gen_random_uuid(),'capstone:read',?,now(),now()+interval '1 day')",
                user,"client-"+key,grant,hex("mcp"+key));
        return new Seed(List.of(n1,n2,linked),job);
    }

    /** 작업 job의 결과 하나를 복사해 비슷한 개념 카드(analysis_analogy·item)를 만든다. */
    private UUID analogyCard(UUID job,UUID a,UUID b) {
        UUID source=jdbc.queryForObject("select id from analysis_result where job_id=? and kind<>'analogy' order by created_at limit 1",UUID.class,job);
        UUID card=copyResult(source,"analogy");
        UUID user=jdbc.queryForObject("select user_id from analysis_result where id=?",UUID.class,card);
        jdbc.update("""
            insert into analysis_analogy(result_id,user_id,job_id,a_note_id,b_note_id,a_note_version,b_note_version,a_heading_path,b_heading_path,
             a_position_key,b_position_key,a_text_sha256,b_text_sha256,difference,similarity) values(?,?,?,?,?,0,0,'[]'::jsonb,'[]'::jsonb,'a','b',?,?,'차이',0.5)
            """,card,user,job,a,b,hex("a"+card),hex("b"+card));
        jdbc.update("insert into analysis_analogy_item(result_id,ordinal,a_item,b_item,a_start_offset,a_end_offset,a_quote,b_start_offset,b_end_offset,b_quote) values(?,0,'가','나',0,1,'가',0,1,'나')",card);
        return card;
    }
    /** 작업 job의 결과 하나를 복사해 연결형 카드(analysis_link)를 만든다. */
    private UUID linkCard(UUID job,UUID a,UUID b) {
        UUID source=jdbc.queryForObject("select id from analysis_result where job_id=? and kind not in ('analogy','link') order by created_at limit 1",UUID.class,job);
        UUID card=copyResult(source,"link");
        UUID user=jdbc.queryForObject("select user_id from analysis_result where id=?",UUID.class,card);
        jdbc.update("""
            insert into analysis_link(result_id,user_id,a_note_id,b_note_id,a_note_version,b_note_version,a_start_offset,a_end_offset,a_quote,
             b_start_offset,b_end_offset,b_quote,reach,pair_fingerprint) values(?,?,?,?,0,0,0,1,'가',0,1,'나','derived',?)
            """,card,user,a,b,hex("pair"+card));
        return card;
    }
    private UUID copyResult(UUID result,String kind) {
        UUID id=UUID.randomUUID();
        jdbc.update("""
            insert into analysis_result select (jsonb_populate_record(null::analysis_result,to_jsonb(r)||jsonb_build_object('id',?::text,'kind',?::text,
             'external_ref',r.external_ref||'-'||?::text,'identity_sha256',?::text,'recommendation_id',gen_random_uuid(),'claim_id',gen_random_uuid(),'claim_sha256',?::text))).*
            from analysis_result r where r.id=?
            """,id.toString(),kind,kind,hex("identity"+id),hex("claim"+id),result);
        return id;
    }
    private UUID concept(UUID user,String label) {
        return jdbc.queryForObject("insert into concept(user_id,label) values(?,?) returning id",UUID.class,user,label);
    }
    private UUID link(UUID user,String name) {
        return jdbc.queryForObject("insert into note_link(user_id,kind,name) values(?,'folder',?) returning id",UUID.class,user,name);
    }
    private void linkNote(UUID note,UUID link,String path) {
        jdbc.update("update note set source='folder',link_id=?,external_path=? where id=?",link,path,note);
    }

    // ---- 비교 ----

    /**
     * 사용자의 행을 표마다 "수:내용 해시"로 모은다. user_id 열이 있는 표는 정보 스키마에서 모두 찾고,
     * 사용자 열이 없는 초기 그래프 표와 비슷한 개념 항목은 그 사용자의 개념·후보·결과를 거쳐 고른다.
     */
    private Map<String,String> rows(UUID user) {
        var out=new TreeMap<String,String>();
        for(String table:jdbc.queryForList("""
              select c.table_name from information_schema.columns c join information_schema.tables t on t.table_schema=c.table_schema and t.table_name=c.table_name
              where c.table_schema='public' and c.column_name='user_id' and t.table_type='BASE TABLE' order by 1
              """,String.class))
            out.put(table,digest("from "+table+" x where x.user_id=?",user));
        out.put("app_user",digest("from app_user x where x.id=?",user));
        out.put("feature_flag",digest("from feature_flag x where x.updated_by=?",user));
        out.put("concept_mention",digest("from concept_mention x where x.concept_id in (select id from concept where user_id=?)",user));
        out.put("concept_merge",digest("from concept_merge x where x.into_concept_id in (select id from concept where user_id=?)",user));
        out.put("relation",digest("from relation x where x.source_concept_id in (select id from concept where user_id=?)",user));
        out.put("relation_evidence",digest("from relation_evidence x where x.evidence_span_id in (select id from evidence_span where user_id=?)",user));
        for(String table:List.of("candidate_step","candidate_claim","verification_result","review"))
            out.put(table,digest("from "+table+" x where x.candidate_id in (select id from candidate where user_id=?)",user));
        out.put("analysis_analogy_item",digest("from analysis_analogy_item x where x.result_id in (select result_id from analysis_analogy where user_id=?)",user));
        return out;
    }
    private String digest(String from,UUID user) {
        return jdbc.queryForObject("select count(*)||':'||coalesce(md5(string_agg(x::text,'|' order by x::text)),'') "+from,String.class,user);
    }
    /** 사용자를 가리키는 열: user_id 열 전부와 app_user를 가리키는 FK 열. 키는 "표.열"이다. */
    private Map<String,String> userColumns() {
        var out=new LinkedHashMap<String,String>();
        jdbc.queryForList("""
            select c.table_name||'.'||c.column_name as key,c.column_name as name from information_schema.columns c
             join information_schema.tables t on t.table_schema=c.table_schema and t.table_name=c.table_name
            where c.table_schema='public' and c.column_name='user_id' and t.table_type='BASE TABLE'
            union
            select cl.relname||'.'||a.attname,a.attname from pg_constraint k join pg_class cl on cl.oid=k.conrelid
             join pg_attribute a on a.attrelid=k.conrelid and a.attnum=any(k.conkey)
            where k.contype='f' and k.confrelid='app_user'::regclass
            order by 1
            """).forEach(row->out.put((String)row.get("key"),(String)row.get("name")));
        return out;
    }
    /** 남은 사용자가 보는 응답. 앞뒤를 글자 그대로 견준다. */
    private Map<String,String> views(String token) throws Exception {
        var out=new LinkedHashMap<String,String>();
        for(String path:List.of("/api/auth/me","/api/features","/api/topics","/api/notes?sort=updated","/api/recommendations","/api/graph/bridges"))
            out.put(path,call("GET",path,null,token).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        return out;
    }

    // ---- 분석 ----

    private UUID analyze(UUID note,String token) throws Exception {
        ready();
        UUID job=UUID.fromString(json(call("POST","/api/notes/"+note+"/recommendation-jobs",null,token).andExpect(status().isAccepted())).path("id").asString());
        ready();assertThat(worker.runOne()).isTrue();
        return job;
    }
    private void answer(UUID job,String token,String action) throws Exception {
        String card=json(call("GET","/api/recommendation-jobs/"+job,null,token).andExpect(status().isOk())).path("recommendations").get(0).path("id").asString();
        call("POST","/api/recommendations/"+card+"/feedback","{\"action\":\""+action+"\"}",token).andExpect(status().isNoContent());
    }
    private String lifecycle(UUID job) { return jdbc.queryForObject("select lifecycle_state from analysis_job where id=?",String.class,job); }
    private int count(String sql,Object... arguments) { return jdbc.queryForObject(sql,Integer.class,arguments); }
    private UUID noteAs(String token,String title,String body) throws Exception { return noteAs(token,title,body,null); }
    private UUID noteAs(String token,String title,String body,UUID topic) throws Exception {
        var fields=new LinkedHashMap<String,Object>();fields.put("title",title);fields.put("topicId",topic);fields.put("body",body);
        return UUID.fromString(json(call("POST","/api/notes",mapper.writeValueAsString(fields),token).andExpect(status().isCreated())).path("id").asString());
    }
    private void ready() { server.enqueue(new ScriptedAiServer.Reply(200,"{\"status\":\"ready\",\"schemaVersion\":\"1.0\",\"profileVersions\":[\"fixture\"]}",Map.of())); }
    private static String hex(String seed) { return AiResponseValidator.hash(seed); }
    private static PipelineOutput output(ObjectNode... results) { return new PipelineOutput(List.of(),List.of(),List.of(results)); }
    private ObjectNode result(Work job,List<UUID> notes,String conclusion) {
        ObjectNode r=mapper.createObjectNode();UUID id=UUID.randomUUID();r.put("id",id.toString());r.put("ref",id.toString());r.put("identitySha256",AiResponseValidator.hash(id.toString()));r.put("kind","graph");r.put("conclusion",conclusion);r.putArray("conditions");r.putArray("trace");
        ObjectNode detail=r.putObject("detail");detail.put("hypothesis",false);var concepts=detail.putObject("path").putArray("concepts");
        for(String label:List.of("재시도","멱등성")) concepts.addObject().put("conceptId",UUID.randomUUID().toString()).put("label",label);
        r.put("derivationStatus","conclusion");r.put("soundness","sound");r.putArray("dependsOn");
        var novelty=r.putArray("noveltyNoteIds");var evidence=r.putArray("evidence");
        for(UUID note:notes) {
            JsonNode doc=job.documents().stream().filter(d->d.path("noteId").asString().equals(note.toString())).findFirst().orElseThrow();
            novelty.add(note.toString());var e=evidence.addObject();e.set("snapshotId",doc.path("snapshotId"));e.put("claimRef","c"+notes.indexOf(note));e.put("startOffset",0);e.put("endOffset",doc.path("body").asString().length());e.put("quote",doc.path("body").asString());
        }
        return r;
    }
}
