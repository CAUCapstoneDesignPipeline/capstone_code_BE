package com.example.capstone.conversion.repository;

import java.time.LocalDate;
import java.util.*;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.*;
import com.example.capstone.conversion.service.SourceStorage.Stored;

@Repository
public class ConversionRepository {
    private static final Logger log=LoggerFactory.getLogger(ConversionRepository.class);
    private final EntityManager em;private final ObjectMapper mapper;
    public ConversionRepository(EntityManager em,ObjectMapper mapper) { this.em=em;this.mapper=mapper; }
    private jakarta.persistence.Query query(String sql,Map<String,?> args) { var q=em.createNativeQuery(sql);args.forEach(q::setParameter);return q; }
    private int write(String sql,Map<String,?> args) { return query(sql,args).executeUpdate(); }
    private List<JsonNode> rows(String sql,Map<String,?> args) { return query(sql,args).getResultList().stream().map(x->mapper.readTree(x.toString())).toList(); }
    private JsonNode one(String sql,Map<String,?> args) { var list=rows(sql,args);return list.isEmpty()?null:list.getFirst(); }
    public void upload(UUID id,UUID user,Stored file) { write("insert into source_file(id,user_id,object_key,media_type,content_sha256,byte_size,page_count) values(:id,:user,:key,:type,:hash,:bytes,:pages)",Map.of("id",id,"user",user,"key",file.key(),"type",file.type(),"hash",file.hash(),"bytes",file.bytes(),"pages",file.pages())); }
    public JsonNode file(UUID user,UUID file,boolean lock) { return one("select to_jsonb(f)::text from source_file f where user_id=:user and id=:file"+(lock?" for update":""),Map.of("user",user,"file",file)); }
    public boolean retained(UUID user,UUID file) { return one("select to_jsonb(exists(select 1 from conversion_confirmation where user_id=:user and file_id=:file and note_id is not null))::text",Map.of("user",user,"file",file)).asBoolean(); }
    public boolean deletedConfirmedNote(UUID user,UUID file) { return one("select to_jsonb(exists(select 1 from conversion_confirmation where user_id=:user and file_id=:file and note_id is null))::text",Map.of("user",user,"file",file)).asBoolean(); }
    public void expireJobs(UUID user) { end("status='failed',error_code='TIMEOUT',lease_token=null,lease_until=null,finished_at=clock_timestamp()","user_id=:user and status in ('queued','running') and deadline<=clock_timestamp()","0",Map.of("user",user)); }
    public JsonNode job(UUID user,UUID job,boolean lock) { return one("select to_jsonb(j)::text from conversion_job j where user_id=:user and id=:job"+(lock?" for update":""),Map.of("user",user,"job",job)); }
    public JsonNode replay(UUID user,String key) { return one("select to_jsonb(s)::text from conversion_submission s where user_id=:user and idempotency_key=:key",Map.of("user",user,"key",key)); }
    public JsonNode active(UUID user,UUID file) { return one("select to_jsonb(j)::text from conversion_job j where user_id=:user and file_id=:file and status in ('queued','running')",Map.of("user",user,"file",file)); }
    public void submit(UUID user,UUID file,UUID job,String key) { write("insert into conversion_submission(user_id,file_id,job_id,idempotency_key) values(:user,:file,:job,:key)",Map.of("user",user,"file",file,"job",job,"key",key)); }
    public void create(UUID user,UUID file,UUID id,String key,String engine) { write("insert into conversion_job(id,user_id,file_id,idempotency_key,status,engine_revision) values(:id,:user,:file,:key,'queued',:engine)",Map.of("id",id,"user",user,"file",file,"key",key,"engine",engine)); }
    public JsonNode confirmation(UUID user,UUID job) { return one("select to_jsonb(c)::text from conversion_confirmation c where user_id=:user and job_id=:job",Map.of("user",user,"job",job)); }
    public boolean confirmationKeyTaken(UUID user,String key) { return one("select to_jsonb(exists(select 1 from conversion_confirmation where user_id=:user and idempotency_key=:key))::text",Map.of("user",user,"key",key)).asBoolean(); }
    public void confirm(UUID user,UUID job,UUID file,String key,String requestHash,UUID note,int version,int revision,String mapping,String sourceHash,String markdownHash,JsonNode mappings) {
        var args=new LinkedHashMap<String,Object>();args.put("user",user);args.put("job",job);args.put("file",file);args.put("key",key);args.put("request",requestHash);args.put("note",note);args.put("version",version);args.put("revision",revision);args.put("mapping",mapping);args.put("source",sourceHash);args.put("markdown",markdownHash);args.put("mappings",mappings.toString());
        write("""
          insert into conversion_confirmation(job_id,user_id,file_id,idempotency_key,request_sha256,note_id,original_note_id,note_version,result_revision,mapping_status,source_sha256,markdown_sha256,mappings)
          values(:job,:user,:file,:key,:request,:note,:note,:version,:revision,:mapping,:source,:markdown,cast(:mappings as jsonb))
          """,args);
    }
    public void cancel(UUID user,UUID job) { end(CANCELLED,"user_id=:user and id=:job and status<>'cancelled'","0",Map.of("user",user,"job",job)); }
    public void tombstone(UUID user,UUID file) {
        write("update source_file set deleted_at=coalesce(deleted_at,clock_timestamp()) where user_id=:user and id=:file",Map.of("user",user,"file",file));
        end(CANCELLED,"user_id=:user and file_id=:file and status<>'cancelled' and not exists(select 1 from conversion_confirmation c where c.job_id=conversion_job.id)","0",Map.of("user",user,"file",file));
        write("update conversion_confirmation set mapping_status='invalidated',mappings=(select coalesce(jsonb_agg(item || '{\"status\":\"invalidated\"}'::jsonb),'[]'::jsonb) from jsonb_array_elements(mappings) item) where user_id=:user and file_id=:file",Map.of("user",user,"file",file));
    }
    public List<JsonNode> dueFiles() { return rows("""
        select to_jsonb(f)::text from source_file f where
         (f.deleted_at is null and f.expires_at<=clock_timestamp() and not exists(select 1 from conversion_confirmation c where c.file_id=f.id and c.note_id is not null))
         or exists(select 1 from conversion_confirmation c join conversion_job j on j.id=c.job_id and j.user_id=c.user_id
          where c.file_id=f.id and c.note_id is null and (j.result is not null or c.mappings<>'[]'::jsonb or
           (f.deleted_at is null and not exists(select 1 from conversion_confirmation retained where retained.file_id=f.id and retained.note_id is not null))))
        order by f.created_at,f.id limit 100
        """,Map.of()); }
    public void purgeDeletedConfirmationContent(UUID user,UUID file) {
        write("update conversion_job j set result=null,result_revision=null,status='cancelled',error_code='SOURCE_GONE',conversion_revision=conversion_revision+1,lease_token=null,lease_until=null where j.user_id=:user and j.file_id=:file and j.result is not null and exists(select 1 from conversion_confirmation c where c.user_id=j.user_id and c.job_id=j.id and c.note_id is null)",Map.of("user",user,"file",file));
        write("update conversion_confirmation set mappings='[]'::jsonb,mapping_status='invalidated' where user_id=:user and file_id=:file and note_id is null and mappings<>'[]'::jsonb",Map.of("user",user,"file",file));
    }
    public List<JsonNode> pendingDeletes() { return rows("select to_jsonb(f)::text from source_file f where deleted_at is not null and physical_deleted_at is null order by deleted_at,id limit 100",Map.of()); }
    public void deleted(UUID id) { write("update source_file set physical_deleted_at=clock_timestamp() where id=:id and deleted_at is not null",Map.of("id",id)); }
    public boolean referenced(UUID key) { return one("select to_jsonb(exists(select 1 from source_file where object_key=:key))::text",Map.of("key",key)).asBoolean(); }
    public JsonNode claim(UUID token) {
        end("status='failed',error_code='TIMEOUT',lease_token=null,lease_until=null,finished_at=clock_timestamp()","status in ('queued','running') and (deadline<=clock_timestamp() or (attempt>=2 and lease_until<clock_timestamp()))","0",Map.of());
        return one("""
          with candidate as (select j.id from conversion_job j join source_file f on f.id=j.file_id and f.user_id=j.user_id
           where f.deleted_at is null and (f.expires_at>clock_timestamp() or exists(select 1 from conversion_confirmation c where c.file_id=f.id and c.note_id is not null))
           and j.deadline>clock_timestamp() and j.attempt<2 and (j.status='queued' or (j.status='running' and j.lease_until<clock_timestamp())) and not j.handwritten
           order by j.created_at,j.id for update of j skip locked limit 1)
          update conversion_job j set status='running',lease_token=:token,lease_until=least(deadline,clock_timestamp()+interval '150 seconds')
          from candidate c where j.id=c.id returning to_jsonb(j)::text
          """,Map.of("token",token));
    }
    /**
     * 필기 변환의 실행 자리가 작업 하나를 꺼낸다. 글자 층 worker의 꺼내기와 같은 일괄 TIMEOUT(마감 지남, 시도 두 번을 다 쓰고 임대가 끝남)을 먼저 하고,
     * 필기 작업(handwritten)만 접수 순서로 꺼낸다. 처음 꺼낼 때 started_at을 적고 마감을 그때부터 300초 + 쪽마다 60초로 바꾼다(접수 때의 마감은 대기 상한이다).
     * 다시 꺼낼 때(임대가 끝난 시도)는 started_at과 마감을 바꾸지 않는다.
     */
    public JsonNode claimHandwriting(UUID token,int baseSeconds,int pageSeconds) {
        end("status='failed',error_code='TIMEOUT',lease_token=null,lease_until=null,finished_at=clock_timestamp()","status in ('queued','running') and (deadline<=clock_timestamp() or (attempt>=2 and lease_until<clock_timestamp()))","0",Map.of());
        return one("""
          with candidate as (select j.id,f.page_count from conversion_job j join source_file f on f.id=j.file_id and f.user_id=j.user_id
           where f.deleted_at is null and (f.expires_at>clock_timestamp() or exists(select 1 from conversion_confirmation c where c.file_id=f.id and c.note_id is not null))
           and j.deadline>clock_timestamp() and j.attempt<2 and (j.status='queued' or (j.status='running' and j.lease_until<clock_timestamp())) and j.handwritten
           order by j.created_at,j.id for update of j skip locked limit 1),
          timed as (select c.id,case when j.started_at is null then clock_timestamp()+make_interval(secs=>cast(:base as integer)+cast(:page as integer)*c.page_count) else j.deadline end as deadline
           from candidate c join conversion_job j on j.id=c.id)
          update conversion_job j set status='running',lease_token=:token,started_at=coalesce(j.started_at,clock_timestamp()),deadline=t.deadline,
           lease_until=least(t.deadline,clock_timestamp()+interval '150 seconds')
          from timed t where j.id=t.id returning to_jsonb(j)::text
          """,Map.of("token",token,"base",baseSeconds,"page",pageSeconds));
    }
    /** 필기 작업의 새 시도. 시도 수를 올리고 이번 시도의 처리한 쪽 수를 0으로 되돌린다. */
    public boolean reserveHandwriting(UUID job,UUID lease,UUID attempt) { return write("update conversion_job set attempt=attempt+1,attempt_id=:attempt,finished_pages=0 where id=:job and lease_token=:lease and status='running' and handwritten and lease_until>clock_timestamp() and deadline>clock_timestamp() and attempt<2",Map.of("job",job,"lease",lease,"attempt",attempt))==1; }
    /** 이번 시도에서 처리가 끝난 쪽 수(공개 progress.finishedPages). 임대가 바뀌었으면 고치지 않는다. */
    public boolean progress(UUID job,UUID lease,int finished) { return write("update conversion_job set finished_pages=:finished where id=:job and lease_token=:lease and status='running' and lease_until>clock_timestamp()",Map.of("job",job,"lease",lease,"finished",finished))==1; }
    /** 쪽 호출 하나를 보내기 직전에 작업의 호출 수를 올린다. 작업 하나의 상한(maxCalls)을 넘게 되거나 임대가 바뀌었으면 올리지 않고 -1이다. */
    public int addPageCall(UUID job,UUID lease,long maxCalls) {
        var row=one("update conversion_job set page_calls=page_calls+1 where id=:job and lease_token=:lease and status='running' and lease_until>clock_timestamp() and page_calls+1<=cast(:max as bigint) returning to_jsonb(page_calls)::text",Map.of("job",job,"lease",lease,"max",maxCalls));
        return row==null?-1:row.asInt();
    }
    /** 필기 작업이 만든 새 작업 행. 쪽은 같은 트랜잭션에서 reserve()가 잡아 둔 달(period)과 쪽 수를 그대로 쓴다. 마감은 대기 상한이다. */
    public void createHandwriting(UUID user,UUID file,UUID id,String key,String engine,UUID trace,LocalDate period,int pages,int queueSeconds) {
        var args=new HashMap<String,Object>();args.put("id",id);args.put("user",user);args.put("file",file);args.put("key",key);args.put("engine",engine);args.put("trace",trace);args.put("period",period);args.put("pages",pages);args.put("queue",queueSeconds);
        write("insert into conversion_job(id,user_id,file_id,idempotency_key,status,engine_revision,handwritten,trace_id,usage_period,reserved_pages,deadline) values(:id,:user,:file,:key,'queued',:engine,true,:trace,:period,:pages,clock_timestamp()+make_interval(secs=>cast(:queue as integer)))",args);
    }
    /** 필기 작업의 결과를 반영해 끝낸다. 정산은 finish와 같고, 토큰 수와 쪽마다의 AI engineRevision을 결과 밖의 열에 함께 쓴다. */
    public void finishHandwriting(UUID job,UUID lease,JsonNode response,String failure,int counted,Long inputTokens,Long outputTokens,JsonNode revisions) {
        var args=new HashMap<String,Object>();args.put("job",job);args.put("lease",lease);args.put("response",response==null?null:response.toString());args.put("failure",failure);args.put("state",failure==null?"succeeded":"failed");args.put("revision",failure==null?1:null);args.put("counted",counted);
        args.put("input",inputTokens);args.put("output",outputTokens);args.put("revisions",revisions==null?null:revisions.toString());
        end("status=:state,error_code=:failure,result=cast(:response as jsonb),result_revision=:revision,lease_token=null,lease_until=null,finished_at=clock_timestamp(),input_tokens=cast(:input as bigint),output_tokens=cast(:output as bigint),page_engine_revisions=cast(:revisions as jsonb)",
            "id=:job and lease_token=:lease and status='running' and lease_until>clock_timestamp() and deadline>clock_timestamp()","least(cast(:counted as integer),t.reserved_pages)",args);
    }
    public boolean reserve(UUID job,UUID lease,UUID attempt) { return write("update conversion_job set attempt=attempt+1,attempt_id=:attempt where id=:job and lease_token=:lease and status='running' and lease_until>clock_timestamp() and deadline>clock_timestamp() and attempt<2",Map.of("job",job,"lease",lease,"attempt",attempt))==1; }
    public boolean heartbeat(UUID job,UUID lease) { return write("update conversion_job set lease_until=least(deadline,clock_timestamp()+interval '150 seconds') where id=:job and lease_token=:lease and status='running' and lease_until>clock_timestamp() and deadline>clock_timestamp()",Map.of("job",job,"lease",lease))==1; }
    /** 필기 작업의 heartbeat. 임대를 늘리고 지금의 마감을 돌려준다. 작업이 이 임대의 것이 아니면(취소, 끝남) null이다. */
    public java.time.Instant extend(UUID job,UUID lease) {
        var row=one("update conversion_job set lease_until=least(deadline,clock_timestamp()+interval '150 seconds') where id=:job and lease_token=:lease and status='running' and lease_until>clock_timestamp() and deadline>clock_timestamp() returning to_jsonb(deadline)::text",Map.of("job",job,"lease",lease));
        return row==null?null:java.time.Instant.parse(row.asString());
    }
    public boolean valid(JsonNode job,UUID lease) { return job!=null && job.path("status").asString().equals("running") && job.path("lease_token").asString().equals(lease.toString()) && java.time.Instant.parse(job.path("lease_until").asString()).isAfter(java.time.Instant.now()) && java.time.Instant.parse(job.path("deadline").asString()).isAfter(java.time.Instant.now()); }
    /** 결과를 반영해 작업을 끝낸다. 끝난 작업이 잡아 둔 쪽은 같은 문장에서 돌려주고 counted(성공한 필기 쪽 수, 잡아 둔 쪽을 넘지 않는다)만 센다. */
    public void finish(UUID job,UUID lease,JsonNode response,String failure,int counted) { var args=new HashMap<String,Object>();args.put("job",job);args.put("lease",lease);args.put("response",response==null?null:response.toString());args.put("failure",failure);args.put("state",failure==null?"succeeded":"failed");args.put("revision",failure==null?1:null);args.put("counted",counted);
        end("status=:state,error_code=:failure,result=cast(:response as jsonb),result_revision=:revision,lease_token=null,lease_until=null,finished_at=clock_timestamp()","id=:job and lease_token=:lease and status='running' and lease_until>clock_timestamp() and deadline>clock_timestamp()","least(cast(:counted as integer),t.reserved_pages)",args); }
    private static final String CANCELLED="status='cancelled',conversion_revision=conversion_revision+1,error_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp(),result=null,result_revision=null";
    /**
     * 작업을 끝난 상태로 바꾸는 문장의 공통 틀이다. 바꾸는 것과 정산(잡아 둔 쪽을 돌려주고 센 쪽을 더하기)이 한 문장이라 따로 빠질 수 없다.
     * PostgreSQL 16의 RETURNING은 고치기 전의 값을 주지 않으므로 대상(잠금)을 먼저 읽고, 작업의 reserved_pages를 0으로 되돌린다. 대상은 예전 단순 UPDATE와 같은 세기(FOR NO KEY UPDATE)로 잠가 conversion_submission·conversion_confirmation의 INSERT가 기다리지 않는다.
     * reserved_pages가 0인 작업(글자 층 작업, 이미 정산한 작업)은 사용량 표를 건드리지 않고 counted_pages도 그대로 둔다. 그래서 같은 작업을 두 번 정산해도 두 번 세지지 않는다.
     * counted는 잡아 둔 쪽이 있는 작업에서 센 쪽 수를 내는 식이다(t.reserved_pages는 고치기 전 값).
     */
    private void end(String set,String where,String counted,Map<String,?> args) {
        var summary=one("""
          with target as (select id,user_id,usage_period,reserved_pages from conversion_job where %1$s order by id for no key update),
          ended as (update conversion_job j set %2$s,counted_pages=case when t.reserved_pages>0 then %3$s else j.counted_pages end,reserved_pages=0
           from target t where j.id=t.id returning t.id,t.user_id,t.usage_period,t.reserved_pages as released,(case when t.reserved_pages>0 then %3$s else 0 end) as counted),
          settled as (select e.user_id,e.usage_period,sum(e.released) as released,sum(e.counted) as counted,min(o.reserved_pages) as before
           from ended e left join conversion_page_usage o on o.user_id=e.user_id and o.period=e.usage_period where e.released>0 group by e.user_id,e.usage_period),
          applied as (update conversion_page_usage u set reserved_pages=greatest(u.reserved_pages-s.released,0),used_pages=u.used_pages+s.counted,updated_at=now()
           from settled s where u.user_id=s.user_id and u.period=s.usage_period returning (s.before<s.released) as clamped)
          select to_jsonb(r)::text from (select (select count(*) from settled) as groups,(select count(*) from applied) as applied,(select count(*) from applied where clamped) as clamped,
           (select coalesce(sum(released),0) from ended) as released,(select coalesce(sum(counted),0) from ended) as counted,
           (select coalesce(jsonb_agg(id),'[]'::jsonb) from (select id from ended where released>0 order by id limit 20) j) as jobs) r
          """.formatted(where,set,counted),args);
        // 정산이 어긋난 흔적만 남긴다. 작업 id와 쪽 수만 적고 쪽 내용이나 사용자 정보는 적지 않는다.
        if(summary!=null && summary.path("applied").asInt()<summary.path("groups").asInt())log.warn("필기 변환 정산: 사용량 줄이 없어 잡아 둔 쪽을 돌려주지 못했다. jobs={} released={} counted={}",summary.path("jobs"),summary.path("released").asInt(),summary.path("counted").asInt());
        if(summary!=null && summary.path("clamped").asInt()>0)log.warn("필기 변환 정산: 사용량 줄의 잡아 둔 쪽이 돌려줄 쪽보다 적어 0으로 맞췄다. jobs={} released={} counted={}",summary.path("jobs"),summary.path("released").asInt(),summary.path("counted").asInt());
    }
    /** 이 계정의 그 달 사용량 줄(used_pages, reserved_pages). 줄이 없으면 null이다. */
    public JsonNode usage(UUID user,LocalDate period) { return one("select to_jsonb(u)::text from conversion_page_usage u where user_id=:user and period=:period",Map.of("user",user,"period",period)); }
    /**
     * 새 필기 변환 작업이 파일의 쪽 수 전부를 잡아 둔다. 한도가 양수이면 used+reserved+pages가 한도 이하일 때만 줄을 만들거나 고친다.
     * 읽고 나서 쓰지 않고 문장 하나로 하며, 같은 계정의 동시 요청은 줄의 잠금이 차례를 정한다. 줄이 없어 새로 넣을 때도 pages가 한도 이하일 때만 넣는다.
     * 고쳐지거나 들어간 줄이 없으면(한도 초과) false다. 한도 0은 막지 않고 세기만 한다.
     */
    public boolean reservePages(UUID user,LocalDate period,int pages,int limit) {
        if(pages<1)throw new IllegalArgumentException("pages must be positive");
        return write("""
          insert into conversion_page_usage(user_id,period,reserved_pages,updated_at)
          select cast(:user as uuid),cast(:period as date),cast(:pages as integer),now() where cast(:limit as integer)=0 or cast(:pages as integer)<=cast(:limit as integer)
          on conflict (user_id,period) do update set reserved_pages=conversion_page_usage.reserved_pages+cast(:pages as integer),updated_at=now()
           where cast(:limit as integer)=0 or conversion_page_usage.used_pages+conversion_page_usage.reserved_pages+cast(:pages as integer)<=cast(:limit as integer)
          """,Map.of("user",user,"period",period,"pages",pages,"limit",limit))==1;
    }
    /**
     * 쪽을 AI 서버로 보내기 직전에 그 달의 지출 줄에 호출 1건과 쪽당 추정 비용을 더한다. 더한 값이 한 달 예산을 넘으면 올리지 않고 false다(그 쪽은 보내지 않는다).
     * 보낸 호출은 성공이든 실패든 모두 센다.
     */
    public boolean spend(LocalDate period,long cost,long budget) {
        if(cost<1)throw new IllegalArgumentException("cost must be positive");
        return write("""
          insert into conversion_spend(period,page_calls,cost_microunits,updated_at)
          select cast(:period as date),1,cast(:cost as bigint),now() where cast(:cost as bigint)<=cast(:budget as bigint)
          on conflict (period) do update set page_calls=conversion_spend.page_calls+1,cost_microunits=conversion_spend.cost_microunits+cast(:cost as bigint),updated_at=now()
           where conversion_spend.cost_microunits+cast(:cost as bigint)<=cast(:budget as bigint)
          """,Map.of("period",period,"cost",cost,"budget",budget))==1;
    }
    /** 그 달의 서버 전체 지출 줄(page_calls, cost_microunits). 줄이 없으면 null이다. */
    public JsonNode spendRow(LocalDate period) { return one("select to_jsonb(s)::text from conversion_spend s where period=:period",Map.of("period",period)); }
}
