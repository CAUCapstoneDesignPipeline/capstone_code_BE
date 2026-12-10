package com.example.capstone.analysis.repository;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.client.AiResponseValidator;

/** Bound, fixed SQL for PostgreSQL snapshots, queue claiming and lease compare-and-swap. */
@Repository
public class AnalysisWorkRepository {
    /** superseded CTE가 돌려준 요청 노트에 이어 실행을 표시한다. 같은 노트가 연속 3회 대체되면 더 표시하지 않는다. */
    public static final String RERUN_SUPERSEDED="""
        update note n set analysis_supersede_streak=n.analysis_supersede_streak+1,analysis_rerequested=(n.analysis_supersede_streak+1<3)
        where n.user_id=:user and n.id in(select note_id from superseded)
        """;
    /** 노트 하나를 요청한 작업(single)과 일괄 접수가 만든 작업(batch)의 구분. analysis_job.queue_class(V23). */
    public static final String SINGLE="single",BATCH="batch";
    private final AnalysisStore db;
    public AnalysisWorkRepository(AnalysisStore db) { this.db=db; }
    public void retireUnresumable(UUID user,UUID note) {
        cancelObsolete(user);
        db.write("""
          update analysis_job j set status='failed',lifecycle_state='failed',finished_at=clock_timestamp(),lease_token=null,lease_until=null,
           failure_code=case when lifecycle_state is null then 'LEGACY_WORK_NOT_RESUMABLE' else 'TIMEOUT' end
          where j.note_id=:note and j.status in ('pending','running') and (j.lifecycle_state is null or j.deadline<=clock_timestamp())
           and exists(select 1 from note n where n.id=j.note_id and n.user_id=:user)
          """,Map.of("user",user,"note",note));
    }
    public JsonNode active(UUID user,UUID note) {
        return db.one("select to_jsonb(j)::text from analysis_job j where j.note_id=:note and j.status in ('pending','running') and exists(select 1 from note n where n.id=j.note_id and n.user_id=:user)",Map.of("user",user,"note",note));
    }
    public List<JsonNode> documents(UUID user,UUID note) {
        return db.rows("""
            select jsonb_build_object('noteId',n.id,'noteVersion',n.version,'inputRevision',n.input_revision,'title',n.title,'body',n.body,
            'topic',jsonb_build_object('id',n.topic_id,'name',coalesce(t.name,'미분류')))::text
            from note n left join topic t on t.id=n.topic_id and t.user_id=n.user_id
            where n.user_id=:user and (n.id=:note or char_length(n.body)<=50000)
            order by (n.id=:note) desc,
             exists(select 1 from analysis_fact f join analysis_snapshot s on s.id=f.snapshot_id and s.user_id=f.user_id
              where f.user_id=:user and s.original_note_id=n.id and s.freshness='current' and s.note_version=n.version and s.input_revision=n.input_revision
               and exists(select 1 from analysis_fact primary_fact join analysis_snapshot primary_snapshot on primary_snapshot.id=primary_fact.snapshot_id and primary_snapshot.user_id=primary_fact.user_id
                where primary_fact.user_id=:user and primary_snapshot.original_note_id=:note and primary_snapshot.freshness='current' and primary_fact.subject_key=f.subject_key)) desc,
             exists(select 1 from analysis_fact f join analysis_snapshot s on s.id=f.snapshot_id and s.user_id=f.user_id
              where f.user_id=:user and s.original_note_id=n.id and s.freshness='current' and s.note_version=n.version and s.input_revision=n.input_revision and f.kind='stated_result') desc,
             n.updated_at desc,n.id limit 20
            """,Map.of("user",user,"note",note));
    }
    /**
     * batch 작업이 실행을 시작할 때 만드는 비교 묶음. 요청 노트와 개념(subject_key)이 겹치는 노트를 먼저, 그다음 가장 최근에 분석이 끝난 노트,
     * 그다음 최근에 고친 노트를 담는다. 일괄 접수된 노트는 아직 사실이 없어 {@link #documents}의 순서로는 모든 작업이 같은(가장 최근에 고친)
     * 노트 묶음을 받는다. 최근에 분석된 노트를 담으면 주제를 번갈아 처리하는 동안 묶음이 다른 주제의 노트로 바뀌어 간다(E1 측정).
     */
    public List<JsonNode> documentsAtStart(UUID user,UUID note) {
        return db.rows("""
            select jsonb_build_object('noteId',n.id,'noteVersion',n.version,'inputRevision',n.input_revision,'title',n.title,'body',n.body,
            'topic',jsonb_build_object('id',n.topic_id,'name',coalesce(t.name,'미분류')))::text
            from note n left join topic t on t.id=n.topic_id and t.user_id=n.user_id
            where n.user_id=:user and (n.id=:note or char_length(n.body)<=50000)
            order by (n.id=:note) desc,
             exists(select 1 from analysis_fact f join analysis_snapshot s on s.id=f.snapshot_id and s.user_id=f.user_id
              where f.user_id=:user and s.original_note_id=n.id and s.freshness='current' and s.note_version=n.version and s.input_revision=n.input_revision
               and exists(select 1 from analysis_fact primary_fact join analysis_snapshot primary_snapshot on primary_snapshot.id=primary_fact.snapshot_id and primary_snapshot.user_id=primary_fact.user_id
                where primary_fact.user_id=:user and primary_snapshot.original_note_id=:note and primary_snapshot.freshness='current' and primary_fact.subject_key=f.subject_key)) desc,
             (select max(d.finished_at) from analysis_job d where d.note_id=n.id and d.lifecycle_state='succeeded') desc nulls last,
             n.updated_at desc,n.id limit 20
            """,Map.of("user",user,"note",note));
    }
    /** 이 사용자의 대기·진행 작업 가운데 기한이 지났거나 이어 실행할 수 없는 것을 끝낸다({@link #retireUnresumable}를 노트 전체에). */
    public void retireUnresumableAll(UUID user) {
        cancelObsolete(user);
        db.write("""
          update analysis_job j set status='failed',lifecycle_state='failed',finished_at=clock_timestamp(),lease_token=null,lease_until=null,
           failure_code=case when lifecycle_state is null then 'LEGACY_WORK_NOT_RESUMABLE' else 'TIMEOUT' end
          where j.status in ('pending','running') and (j.lifecycle_state is null or j.deadline<=clock_timestamp())
           and exists(select 1 from note n where n.id=j.note_id and n.user_id=:user)
          """,Map.of("user",user));
    }
    /**
     * 일괄 접수. 대상 노트마다 batch 작업을 바로 만들고 만든 수를 준다. 비교할 노트 묶음은 만들지 않는다(선점할 때 {@link #documentsAtStart}).
     * 넘어가는 노트: 본문이 비었거나(공백뿐 포함) 50,000자를 넘음, 지금 version이 이미 분석됨, 이미 대기·진행 중. ids가 null이면 이 사용자의 노트 전부를 본다.
     * deadline은 기다림의 상한이고 처음 선점할 때 실행 기한으로 다시 정한다.
     * 이 사용자의 기다리는(대기·진행) batch 작업은 maxWaiting개까지다. 자리가 모자라면 최근에 고친 노트(연결된 노트는 바깥 파일의 수정 시각)부터 만든다.
     * 호출자가 사용자 행을 잠가 같은 사용자의 접수가 겹치지 않는다.
     */
    public int createBatch(UUID user,List<UUID> ids,Instant deadline,String extractor,int maxWaiting) {
        var p=new LinkedHashMap<String,Object>();
        p.put("user",user);p.put("all",ids==null);p.put("ids",ids==null||ids.isEmpty()?List.of(new UUID(0,0)):ids);
        p.put("deadline",deadline);p.put("extractor",extractor);p.put("max",maxWaiting);
        return db.write("""
          with picked as (select n.id,n.version,n.input_revision from note n
            where n.user_id=:user and (:all=true or n.id in (:ids))
             and n.body !~ '^\\s*$' and char_length(n.body)<=50000
             and not exists(select 1 from analysis_job j where j.note_id=n.id and j.note_version=n.version and j.lifecycle_state='succeeded')
             and not exists(select 1 from analysis_job j where j.note_id=n.id and j.status in ('pending','running'))
            order by coalesce(n.external_modified_at,n.updated_at) desc,n.id
            limit greatest(0,:max-(select count(*) from analysis_job w where w.user_id=:user and w.queue_class='batch' and w.lifecycle_state in ('queued','running')))),
           created as (insert into analysis_job(id,user_id,note_id,note_version,status,extractor,lifecycle_state,input_revision,deadline,contract_revision,runtime_epoch,queue_class)
            select gen_random_uuid(),:user,p.id,p.version,'pending',:extractor,'queued',p.input_revision,:deadline,'ai-integration-2026-10-30-adopted.1',
             (select epoch from analysis_runtime_fence where singleton),'batch' from picked p returning note_id)
          update note set analysis_rerequested=false,analysis_supersede_streak=0 where user_id=:user and id in (select note_id from created)
          """,p);
    }
    public String latestPolicy(UUID user) {
        JsonNode value=db.one("select to_jsonb(extractor)::text from analysis_job where user_id=:user order by created_at desc,id desc limit 1",Map.of("user",user));return value==null?null:value.asString();
    }
    public void advanceGraph(UUID user) { db.write("update app_user set graph_revision=graph_revision+1 where id=:user",Map.of("user",user)); }
    /**
     * 노트 삭제로 개념을 풀거나 작업을 물릴 때 그래프 revision을 올린다. 다른 작업의 그래프 게시({@link #advanceGraph})와 달리
     * 대기·진행 중인 작업이 기록한 revision도 함께 올려 이 변화만으로는 대체되지 않게 한다. 지운 노트가 입력에 든 작업은
     * 같은 트랜잭션의 무효화가 따로 끝낸다. 이미 다른 게시보다 늦은 작업은 그대로 낡은 것으로 남는다.
     */
    public void advanceGraphForRetraction(UUID user) {
        advanceGraph(user);
        db.write("""
          update analysis_job j set graph_revision=u.graph_revision from app_user u
          where u.id=:user and j.user_id=:user and j.lifecycle_state in ('queued','running') and j.graph_revision=u.graph_revision-1
          """,Map.of("user",user));
    }
    // graph_revision은 첫 선점 때 기록한다. 대기 중에 다른 작업이 그래프를 게시해도 이 작업이 대체되지 않는다.
    public void create(UUID id,UUID user,UUID note,int version,long input,Instant deadline,String extractor,boolean explicit) {
        db.write("""
          insert into analysis_job(id,user_id,note_id,note_version,status,extractor,lifecycle_state,input_revision,deadline,contract_revision,runtime_epoch)
          values(:id,:user,:note,:version,'pending',:extractor,'queued',:input,:deadline,'ai-integration-2026-10-30-adopted.1',(select epoch from analysis_runtime_fence where singleton))
          """,Map.of("id",id,"user",user,"note",note,"version",version,"input",input,"deadline",deadline,"extractor",extractor));
        // 새 작업이 생기면 이어 실행 표시를 해제한다. 사용자의 명시 요청은 연속 대체 횟수도 처음부터 센다.
        db.write("update note set analysis_rerequested=false,analysis_supersede_streak=case when :explicit=true then 0 else analysis_supersede_streak end where id=:note and user_id=:user",
                Map.of("note",note,"user",user,"explicit",explicit));
    }
    public JsonNode nextRerequested() {
        return db.one("select jsonb_build_object('noteId',id,'userId',user_id)::text from note where analysis_rerequested order by updated_at,id limit 1",Map.of());
    }
    public boolean lockRerequested(UUID user,UUID note) {
        return db.one("select to_jsonb(id)::text from note where id=:note and user_id=:user and analysis_rerequested for update",Map.of("user",user,"note",note))!=null;
    }
    public void clearRerequest(UUID user,UUID note) { db.write("update note set analysis_rerequested=false where id=:note and user_id=:user",Map.of("user",user,"note",note)); }
    public boolean rerequested(UUID user,UUID note) {
        JsonNode row=db.one("select to_jsonb(analysis_rerequested)::text from note where id=:note and user_id=:user",Map.of("user",user,"note",note));return row!=null && row.asBoolean();
    }
    public void succeeded(UUID user,UUID note) { db.write("update note set analysis_supersede_streak=0 where id=:note and user_id=:user",Map.of("user",user,"note",note)); }
    public void supersede(UUID user,UUID job,UUID token) {
        db.write("""
          with superseded as (update analysis_job set status='failed',lifecycle_state='superseded',failure_code='STALE_INPUT',finished_at=clock_timestamp(),lease_token=null,lease_until=null
           where id=:job and user_id=:user and runtime_epoch=(select epoch from analysis_runtime_fence where singleton) and lease_token=:token and lifecycle_state='running'
            and lease_until>clock_timestamp() and deadline>clock_timestamp() returning note_id)
          """+RERUN_SUPERSEDED,Map.of("user",user,"job",job,"token",token));
    }
    public void snapshot(UUID job,UUID user,JsonNode doc) {
        var p=new LinkedHashMap<String,Object>();
        p.put("id",UUID.randomUUID()); p.put("job",job);p.put("user",user);p.put("note",UUID.fromString(doc.path("noteId").asString()));
        p.put("version",doc.path("noteVersion").asInt());p.put("revision",doc.path("inputRevision").asLong());p.put("title",doc.path("title").asString());
        p.put("body",doc.path("body").asString());p.put("hash",AiResponseValidator.hash(doc.path("body").asString()));
        p.put("topic",doc.path("topic").path("id").isNull()?null:UUID.fromString(doc.path("topic").path("id").asString()));
        db.write("""
          insert into analysis_snapshot(id,user_id,job_id,note_id,original_note_id,note_version,input_revision,topic_id,title,body,body_sha256)
          values(:id,:user,:job,:note,:note,:version,:revision,:topic,:title,:body,:hash)
          """,p);
    }
    public JsonNode job(UUID user,UUID job) { return db.one("select to_jsonb(j)::text from analysis_job j where id=:job and user_id=:user",Map.of("user",user,"job",job)); }
    public boolean runtimeCurrent(UUID job) {
        JsonNode row=db.one("select to_jsonb(j.runtime_epoch=f.epoch)::text from analysis_job j cross join analysis_runtime_fence f where j.id=:job and f.singleton",Map.of("job",job));return row!=null && row.asBoolean();
    }
    // 최종 게시 직전에 공유 잠금을 얻는다. 비활성화 응답은 진행 중인 게시 트랜잭션 뒤에 선형화된다.
    public boolean lockRuntimeCurrent(UUID job) {
        lockRuntime();
        return runtimeCurrent(job);
    }
    public void lockRuntime() { db.one("select to_jsonb(epoch)::text from analysis_runtime_fence where singleton for share",Map.of()); }
    public void cancelJob(UUID job) {
        db.write("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where id=:job and lifecycle_state in ('queued','running')",Map.of("job",job));
    }
    private void cancelObsolete(UUID user) {
        db.write("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where user_id=:user and lifecycle_state in ('queued','running') and runtime_epoch<>(select epoch from analysis_runtime_fence where singleton)",Map.of("user",user));
    }
    public void expire() {
        db.write("update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp() where lifecycle_state in ('queued','running') and runtime_epoch<>(select epoch from analysis_runtime_fence where singleton)",Map.of());
        db.write("""
          update analysis_job set status='failed',lifecycle_state='failed',failure_code='TIMEOUT',finished_at=clock_timestamp(),lease_token=null,lease_until=null
          where lifecycle_state in ('queued','running') and (deadline<=clock_timestamp() or (attempt>=3 and lease_until<clock_timestamp()))
          """,Map.of());
    }
    /**
     * 다음 작업을 선점한다. single(노트 하나를 요청한 작업)을 먼저 지금처럼 접수 순서로 처리한다. single 선점은 일괄 작업이 없을 때와 같은 문장이라
     * 대기 중인 batch가 많아도 느려지지 않는다. batch(일괄 접수)는 받을 single이 없을 때만 {@link #claimBatch}로 시작한다.
     */
    public JsonNode claim(UUID token,long runSeconds) {
        expire();
        JsonNode single=db.one("""
          with candidate as (select id from analysis_job where user_id is not null and deadline>clock_timestamp() and attempt<3 and queue_class='single'
           and (lifecycle_state='queued' or (lifecycle_state='running' and lease_until<clock_timestamp())) order by created_at,id for update skip locked limit 1)
          update analysis_job j set status='running',lifecycle_state='running',attempt=attempt+1,lease_token=:token,
           lease_until=least(deadline,clock_timestamp()+interval '60 seconds'),started_at=coalesce(started_at,clock_timestamp()),
           graph_revision=coalesce(j.graph_revision,(select u.graph_revision from app_user u where u.id=j.user_id))
          from candidate c where j.id=c.id returning to_jsonb(j)::text
          """,Map.of("token",token));
        return single!=null?single:claimBatch(token,runSeconds);
    }
    /**
     * batch 작업 하나를 선점한다. 계정마다 차례를 돌린다: 대기 중인 batch가 있는 계정 가운데 마지막으로 batch를 시작한 때가 가장 오래된 계정
     * (시작한 적 없는 계정이 가장 앞, 같으면 먼저 기다린 계정)을 고르고, 그 계정의 작업 가운데서 하나를 시작할 때마다 다시 따진다:
     * (1) 다른 주제에 분석된 노트가 있는 노트 (2) 같은 주제에 분석된 노트가 적은 노트 (3) 마지막 분석이 오래전에 끝난 주제의 노트(분석된 적 없는 주제가 가장 앞)
     * (4) 최근에 고친 노트(연결된 노트는 바깥 파일의 수정 시각). 미분류 노트끼리는 같은 주제로 본다.
     * 주제별 분석 수와 마지막 분석 시각은 고른 계정의 노트에서 한 번만 모아 대기 작업에 붙인다. 대기 작업마다 노트 전체를 다시 세지 않으므로
     * 비용은 대기 작업 수와 그 계정의 노트 수의 합에 비례한다(곱이 아니다). 계정의 마지막 시작 시각은 색인(analysis_job_batch_started)으로 찾는다.
     * 처음 선점할 때 기한을 그때부터 runSeconds로 다시 정해 기다린 시간이 기한에 들어가지 않는다.
     */
    private JsonNode claimBatch(UUID token,long runSeconds) {
        return db.one("""
          with claimable as (select j.id,j.user_id,j.created_at from analysis_job j
           where j.queue_class='batch' and j.user_id is not null and j.deadline>clock_timestamp() and j.attempt<3
            and (j.lifecycle_state='queued' or (j.lifecycle_state='running' and j.lease_until<clock_timestamp()))),
          turn as (select c.user_id from claimable c group by c.user_id
           order by (select max(s.started_at) from analysis_job s where s.user_id=c.user_id and s.queue_class='batch' and s.started_at is not null) nulls first,
            min(c.created_at),c.user_id
           limit 1),
          analyzed_note as (select coalesce(n.topic_id,'00000000-0000-0000-0000-000000000000'::uuid) topic_key,max(d.finished_at) finished_at
           from note n join analysis_job d on d.note_id=n.id
           where n.user_id=(select user_id from turn) and d.lifecycle_state='succeeded' group by n.id,n.topic_id),
          analyzed_topic as (select topic_key,count(*) notes,max(finished_at) finished_at from analyzed_note group by topic_key),
          analyzed_total as (select coalesce(sum(notes),0) notes from analyzed_topic),
          candidate as (select j.id from analysis_job j join claimable c on c.id=j.id join note n on n.id=j.note_id
            left join analyzed_topic a on a.topic_key=coalesce(n.topic_id,'00000000-0000-0000-0000-000000000000'::uuid)
           where c.user_id=(select user_id from turn)
           order by (select notes from analyzed_total)-coalesce(a.notes,0)>0 desc,
            coalesce(a.notes,0),
            a.finished_at nulls first,
            coalesce(n.external_modified_at,n.updated_at) desc,
            j.created_at,j.id
           for update of j skip locked limit 1),
          timing as (select j.id,case when j.started_at is null then clock_timestamp()+make_interval(secs=>:run) else j.deadline end deadline
           from analysis_job j join candidate c on c.id=j.id)
          update analysis_job j set status='running',lifecycle_state='running',attempt=attempt+1,lease_token=:token,deadline=t.deadline,
           lease_until=least(t.deadline,clock_timestamp()+interval '60 seconds'),started_at=coalesce(started_at,clock_timestamp()),
           graph_revision=coalesce(j.graph_revision,(select u.graph_revision from app_user u where u.id=j.user_id))
          from timing t where j.id=t.id returning to_jsonb(j)::text
          """,Map.of("token",token,"run",runSeconds));
    }
    /** 기다리던 batch 작업을 사용자가 직접 요청하면 single로 올린다. 기한은 그때부터 runSeconds다. 이미 실행 중이면 그대로 둔다. */
    public boolean promote(UUID job,long runSeconds) {
        return db.write("update analysis_job set queue_class='single',deadline=clock_timestamp()+make_interval(secs=>:run) where id=:job and queue_class='batch' and lifecycle_state='queued'",
                Map.of("job",job,"run",runSeconds))==1;
    }
    public int snapshotCount(UUID user,UUID job) {
        return db.one("select to_jsonb(count(*))::text from analysis_snapshot where user_id=:user and job_id=:job",Map.of("user",user,"job",job)).asInt();
    }
    /** 선점할 때 묶음을 만든 batch 작업의 판을 그 묶음의 요청 노트 판으로 맞춘다. */
    public void restamp(UUID job,int version,long input) {
        db.write("update analysis_job set note_version=:version,input_revision=:input where id=:job",Map.of("job",job,"version",version,"input",input));
    }
    public List<JsonNode> snapshots(UUID user,UUID job) {
        return db.rows("""
          select jsonb_build_object('snapshotId',s.id,'noteId',s.original_note_id,'noteVersion',s.note_version,'inputRevision',s.input_revision,
           'title',s.title,'body',s.body,'bodySha256',s.body_sha256,'topic',jsonb_build_object('id',s.topic_id,'name',coalesce(t.name,'미분류')))::text
          from analysis_snapshot s left join topic t on t.id=s.topic_id and t.user_id=s.user_id where s.user_id=:user and s.job_id=:job order by s.original_note_id
          """,Map.of("user",user,"job",job));
    }
    public boolean heartbeat(UUID job,UUID token) {
        return db.write("""
          update analysis_job set lease_until=least(deadline,clock_timestamp()+interval '60 seconds')
          where id=:job and runtime_epoch=(select epoch from analysis_runtime_fence where singleton) and lease_token=:token and lifecycle_state='running' and lease_until>clock_timestamp() and deadline>clock_timestamp()
          """,Map.of("job",job,"token",token))==1;
    }
    public boolean lockValid(UUID user,UUID job,UUID token) {
        JsonNode found=db.one("""
          select to_jsonb(j.id)::text from analysis_job j where j.id=:job and j.user_id=:user and j.lease_token=:token
           and j.runtime_epoch=(select epoch from analysis_runtime_fence where singleton) and j.lifecycle_state='running' and j.lease_until>clock_timestamp() and j.deadline>clock_timestamp() for update
          """,Map.of("job",job,"user",user,"token",token));
        return found!=null;
    }
    public boolean inputsCurrent(UUID user,UUID job) {
        return db.one("""
          select to_jsonb(not exists(select 1 from analysis_snapshot s left join note n on n.id=s.note_id and n.user_id=s.user_id
           where s.job_id=:job and s.user_id=:user and (n.id is null or s.freshness<>'current' or n.input_revision<>s.input_revision
           or n.version<>s.note_version or n.body<>s.body))
           and exists(select 1 from analysis_job j join app_user u on u.id=j.user_id where j.id=:job and j.user_id=:user and j.graph_revision=u.graph_revision))::text
          """,Map.of("user",user,"job",job)).asBoolean();
    }
    public boolean finish(UUID job,UUID token,String state,String failure) {
        var p=new LinkedHashMap<String,Object>();p.put("job",job);p.put("token",token);p.put("state",state);p.put("failure",failure);
        return db.write("""
          update analysis_job set status=case when :state='succeeded' then 'succeeded' else 'failed' end,lifecycle_state=:state,
           failure_code=:failure,finished_at=clock_timestamp(),lease_token=null,lease_until=null where id=:job and runtime_epoch=(select epoch from analysis_runtime_fence where singleton) and lease_token=:token and lifecycle_state='running' and lease_until>clock_timestamp() and deadline>clock_timestamp()
          """,p)==1;
    }
    public List<UUID> activeUsers() { return db.rows("select distinct to_jsonb(user_id)::text from analysis_job where user_id is not null and lifecycle_state in ('queued','running') order by 1",Map.of()).stream().map(n->UUID.fromString(n.asString())).toList(); }
    public void cancelUser(UUID user) {
        db.write("""
          update analysis_job set status='failed',lifecycle_state='cancelled',failure_code='CANCELLED',lease_token=null,lease_until=null,finished_at=clock_timestamp()
          where user_id=:user and lifecycle_state in ('queued','running')
          """,Map.of("user",user));
        // 취소된 요청은 AI가 다시 켜져도 자동으로 이어 실행하지 않는다.
        db.write("update note set analysis_rerequested=false where user_id=:user and analysis_rerequested",Map.of("user",user));
    }
    public List<UUID> rerequestedUsers() {
        return db.rows("select distinct to_jsonb(user_id)::text from note where analysis_rerequested order by 1",Map.of()).stream().map(n->UUID.fromString(n.asString())).toList();
    }
    public JsonNode cachedFacts(UUID user,String key,UUID note) {
        return db.one("""
          select st.response::text from analysis_stage st join analysis_job j on j.id=st.job_id and j.user_id=st.user_id
           join analysis_snapshot s on s.job_id=st.job_id and s.user_id=st.user_id and s.original_note_id=:note
          where st.user_id=:user and st.operation='FACTS' and st.stage_key=:key and j.status='succeeded'
           and s.freshness='current' and not jsonb_exists(st.response,'_pending')
          order by st.created_at desc,st.id desc limit 1
          """,Map.of("user",user,"key",key,"note",note));
    }
    public JsonNode checkpoint(UUID job,String key,String hash) {
        return db.one("select response::text from analysis_stage where job_id=:job and stage_key=:key and request_sha256=:hash and not jsonb_exists(response,'_pending')",Map.of("job",job,"key",key,"hash",hash));
    }
    public boolean reserve(UUID id,UUID user,UUID job,String key,String operation,String hash) {
        return db.one("""
          insert into analysis_stage(id,user_id,job_id,stage_key,operation,request_sha256,response,attempts,duration_ms)
          values(:id,:user,:job,:key,:operation,:hash,'{"_pending":true}',1,0)
          on conflict(job_id,stage_key) do update set attempts=analysis_stage.attempts+1
          where analysis_stage.request_sha256=excluded.request_sha256 and analysis_stage.operation=excluded.operation
           and analysis_stage.attempts<3 and jsonb_exists(analysis_stage.response,'_pending') returning to_jsonb(attempts)::text
          """,Map.of("id",id,"user",user,"job",job,"key",key,"operation",operation,"hash",hash))!=null;
    }
    public void checkpoint(UUID id,UUID user,UUID job,String key,String operation,String hash,JsonNode response,int attempts,long millis) {
        db.write("""
          update analysis_stage set response=cast(:response as jsonb),duration_ms=:millis
          where id=:id and user_id=:user and job_id=:job and stage_key=:key and operation=:operation and request_sha256=:hash
           and jsonb_exists(response,'_pending')
          """,Map.of("id",id,"user",user,"job",job,"key",key,"operation",operation,"hash",hash,"response",db.json(response),"millis",millis));
    }
}
