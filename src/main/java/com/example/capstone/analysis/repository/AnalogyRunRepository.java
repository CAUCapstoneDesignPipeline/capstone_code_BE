package com.example.capstone.analysis.repository;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 비슷한 개념 추천의 실행 줄(analysis_analogy_run, docs #69). 분석 작업이 일반 결과를 게시할 때 대기(queued) 행을 만들고,
 * 추천 전용 worker가 오래된 순으로 하나씩 실행 중(running)으로 바꿔 살아 있다는 표시(lease)를 남기며 돌린 뒤 끝난 상태로 닫는다.
 * 추천 worker는 선점하기 전에 줄의 맨 앞 계정({@link #head})의 대기 행에 닫기 규칙을 적용한다({@link #closeQueued}, docs #85). 시간 초과로 카드 없이 끝난 실행은
 * 닫는 대신 한 번 대기로 되돌린다({@link #retryTimeout}).
 * 모든 쓰기는 그 행의 user_id 범위이고, 실행 중 행은 lease_token이 같을 때만 바꾼다. 한가할 때 채우기가 분석 작업에 양보할지 보는 조회도 여기 있다.
 */
@Repository
public class AnalogyRunRepository {
    /** worker가 선점할 수 있는 대기 작업(claim과 같은 조건)이나 다시 요청된 노트. */
    private static final String WAITING="""
        select to_jsonb(exists(select 1 from analysis_job j where j.user_id is not null and j.deadline>clock_timestamp() and j.attempt<3
          and (j.lifecycle_state='queued' or (j.lifecycle_state='running' and j.lease_until<clock_timestamp())))
         or exists(select 1 from note n where n.analysis_rerequested))::text
        """;
    /** 그 작업의 노트에 더 새 분석 작업이 성공해 일반 결과를 게시했는지(만든 순서로 비교한다. 같은 노트의 작업은 하나씩만 돈다). */
    private static final String NEWER="""
        exists(select 1 from analysis_job j join analysis_job newer on newer.user_id=j.user_id and newer.note_id=j.note_id
         where j.id=:job and j.user_id=:user and newer.lifecycle_state='succeeded' and (newer.created_at,newer.id)>(j.created_at,j.id))
        """;
    /**
     * 그 실행의 결과가 낡았는지: 노트의 더 새 작업이 성공했거나({@link #NEWER}), 요청 노트가 지워졌거나 지금 본문이 그 작업의 스냅숏과 다르다
     * (분석이 끝난 뒤 다시 분석하지 않고 노트를 고쳤다). 낡은 실행은 카드를 버리고 SUPERSEDED로 닫는다.
     */
    private static final String STALE=NEWER+"""
         or not exists(select 1 from analysis_job j join note n on n.id=j.note_id and n.user_id=j.user_id
          join analysis_snapshot s on s.job_id=j.id and s.user_id=j.user_id and s.original_note_id=j.note_id
          where j.id=:job and j.user_id=:user and n.body=s.body)
        """;
    /**
     * 그 사용자(c.user_id)의 분석이 끝나지 않았는지: 살아 있는 실행 중 분석 작업({@link #analysisRunning}과 같은 뜻), 분석 worker가 선점할 대기 작업이나 표시가 끊긴
     * 실행 중 작업({@link #WAITING}과 같은 조건), 대체돼 이어 실행을 기다리는 노트(analysis_rerequested, 분석 worker가 대기 작업이 없을 때 작업으로 만들고 표시를 지운다).
     * 이런 작업은 곧 그 사용자의 대기 실행을 만들므로 추천 worker는 그동안 그 사용자의 실행을 선점하지 않는다(docs #85, 함께 올린 노트가 서로의 후보가 되게).
     */
    private static final String ANALYZING="""
        exists(select 1 from analysis_job j where j.user_id=c.user_id and ((j.lifecycle_state='running' and j.lease_until>clock_timestamp())
          or (j.deadline>clock_timestamp() and j.attempt<3 and (j.lifecycle_state='queued' or (j.lifecycle_state='running' and j.lease_until<clock_timestamp())))))
         or exists(select 1 from note n where n.user_id=c.user_id and n.analysis_rerequested)
        """;
    /** {@link #STALE}을 대기 행 r마다 본다(행의 작업과 사용자로). */
    private static final String QUEUED_STALE=STALE.replace(":job","r.job_id").replace(":user","r.user_id");
    /** 살아 있다는 표시의 길이. 추천 worker가 10초마다 늘린다(분석 작업의 lease와 같다). */
    public static final int LEASE_SECONDS=60;
    private final AnalysisStore db;
    public AnalogyRunRepository(AnalysisStore db) { this.db=db; }

    /** 기다리는 분석 작업이 있는지(한가할 때 채우기). */
    public boolean waiting() { return db.one(WAITING,Map.of()).asBoolean(); }
    /** 일반 분석이 도는 중인지: 살아 있다는 표시가 남은 실행 중 분석 작업이 있다. 추천은 이때 임베딩 요청을 새로 보내지 않는다. */
    public boolean analysisRunning() {
        return db.one("select to_jsonb(exists(select 1 from analysis_job where lifecycle_state='running' and lease_until>clock_timestamp()))::text",Map.of()).asBoolean();
    }

    /** 분석 작업이 일반 결과를 게시하는 트랜잭션에서 그 작업의 대기 행을 만든다. 작업당 한 행이다. */
    public void enqueue(UUID job,UUID user) {
        db.write("insert into analysis_analogy_run(job_id,user_id,status,queued_at) values(:job,:user,'queued',clock_timestamp()) on conflict(job_id) do nothing",
                Map.of("job",job,"user",user));
    }
    /**
     * 같은 노트의 더 오래된 작업의 대기 행을 skipped·SUPERSEDED로 닫는다(한 노트의 대기 행은 가장 새 것 하나만 남긴다). job은 방금 성공한 작업이다.
     * 시작하지 않았으므로 끝난 시각은 시작 시각과 같다(되돌리기 전 시작 시각이 있으면 그 값).
     */
    public int supersedeQueued(UUID user,UUID note,UUID job) {
        return db.write("""
          update analysis_analogy_run r set status='skipped',reason='SUPERSEDED',started_at=coalesce(r.started_at,statement_timestamp()),
           finished_at=coalesce(r.started_at,statement_timestamp()),lease_token=null,lease_until=null
          from analysis_job old,analysis_job newer
          where r.status='queued' and r.user_id=:user and old.id=r.job_id and old.user_id=r.user_id and old.note_id=:note
           and newer.id=:job and newer.user_id=:user and (old.created_at,old.id)<(newer.created_at,newer.id)
          """,Map.of("user",user,"note",note,"job",job));
    }
    /**
     * AI 사용이 꺼져 대기 중인 실행과 살아 있다는 표시가 끊긴 실행 중 행을 모두 skipped·reason으로 닫는다(계정을 가리지 않는다). 닫은 수.
     * 고를 때 잠긴 행(노트 삭제·선점 중)은 건너뛰어, 사용자 잠금을 먼저 잡는 노트 삭제와 잠금을 기다리며 엇갈리지 않는다. 남은 행은 다음 tick이 닫는다.
     */
    public int skipQueued(String reason) {
        return db.write("""
          with picked as (select job_id from analysis_analogy_run
           where status='queued' or (status='running' and lease_until<clock_timestamp()) for update skip locked)
          update analysis_analogy_run r set status='skipped',reason=:reason,started_at=coalesce(r.started_at,statement_timestamp()),
           finished_at=coalesce(r.started_at,statement_timestamp()),lease_token=null,lease_until=null
          from picked p where r.job_id=p.job_id
          """,Map.of("reason",reason));
    }

    /** 가장 오래된 대기 실행의 사용자(줄의 맨 앞, 선점과 같은 순서). 대기 실행이 없으면 null이다. */
    public UUID head() {
        JsonNode row=db.one("select to_jsonb(user_id)::text from analysis_analogy_run where status='queued' order by queued_at,job_id limit 1",Map.of());
        return row==null?null:UUID.fromString(row.asString());
    }
    /**
     * 그 사용자의 대기 실행을 돌리지 않고 skipped·reason으로 닫는다(docs #85, 추천 worker가 실행에 앞서 색인하는 동안의 닫기 규칙). stale이면 낡은 실행
     * ({@link #STALE}, 선점 때와 같은 판정)만 닫고, 아니면 모두 닫는다(기능이 꺼진 계정). 시작하지 않았으므로 끝난 시각은 시작 시각과 같다. 닫은 수.
     * 고를 때 잠긴 행(노트 삭제·선점 중)은 {@link #skipQueued(String)}처럼 건너뛰고 다음 차례가 다시 본다.
     */
    public int closeQueued(UUID user,String reason,boolean stale) {
        return db.write("""
          with picked as (select r.job_id from analysis_analogy_run r where r.status='queued' and r.user_id=:user and (%s) for update skip locked)
          update analysis_analogy_run r set status='skipped',reason=:reason,started_at=coalesce(r.started_at,statement_timestamp()),
           finished_at=coalesce(r.started_at,statement_timestamp()),lease_token=null,lease_until=null
          from picked p where r.job_id=p.job_id and r.status='queued'
          """.formatted(stale?QUEUED_STALE:"true"),Map.of("user",user,"reason",reason));
    }

    /** 선점하되 사용자를 가리지 않는다({@link #claim(UUID,int,UUID)}). */
    public JsonNode claim(UUID token,int limit) { return claim(token,limit,null); }
    /**
     * 다음 실행을 하나 선점한다. 여러 서버(배포 때 옛 프로세스와 새 프로세스)가 겹쳐도 실행 중인 추천은 하나이도록 선점을 advisory lock으로 한 줄로 세운다.
     * (1) 살아 있다는 표시가 끊긴 실행 중 행은 대기로 되돌리고 requeues를 올린다. 이미 limit번 되돌린 행은 failed·INTERNAL로 닫는다.
     * (2) 표시가 살아 있는 실행 중 행이 있으면(다른 프로세스가 돌리는 중) 선점하지 않는다. (3) 가장 오래된 대기 행을 실행 중으로 바꾼다.
     * user가 있으면 가장 오래된 대기 행이 그 사용자의 것일 때만 바꾼다(추천 worker가 그 사용자의 대기 노트를 모두 색인한 뒤 부른다. 그 사이 줄의 맨 앞이 바뀌었으면
     * 다음 차례가 다시 본다). 그 행의 사용자의 분석이 끝나지 않았으면({@link #ANALYZING}) 바꾸지 않는다. (1)·(2)는 그와 상관없이 한다.
     * 줄은 하나라 맨 앞 사용자가 분석 중인 동안 다른 사용자의 대기 실행도 기다린다.
     * 다른 프로세스가 선점 중이거나 선점할 행이 없으면 null이다. 돌려주는 값은 그 행과 작업의 요청 노트·그래프 revision·입력 정책이다.
     */
    public JsonNode claim(UUID token,int limit,UUID user) {
        if(!db.one("select to_jsonb(pg_try_advisory_xact_lock(hashtext('analysis_analogy_run.claim')))::text",Map.of()).asBoolean()) return null;
        db.write("""
          update analysis_analogy_run set status='failed',reason='INTERNAL',cards=0,finished_at=greatest(clock_timestamp(),started_at),lease_token=null,lease_until=null
          where status='running' and lease_until<clock_timestamp() and requeues>=:limit
          """,Map.of("limit",limit));
        db.write("""
          update analysis_analogy_run set status='queued',requeues=requeues+1,lease_token=null,lease_until=null
          where status='running' and lease_until<clock_timestamp()
          """,Map.of());
        if(db.one("select to_jsonb(exists(select 1 from analysis_analogy_run where status='running'))::text",Map.of()).asBoolean()) return null;
        var p=new LinkedHashMap<String,Object>();p.put("token",token);p.put("lease",LEASE_SECONDS);
        if(user!=null) p.put("user",user);
        return db.one("""
          with candidate as (select job_id,user_id from analysis_analogy_run where status='queued' order by queued_at,job_id for update skip locked limit 1),
          claimed as (update analysis_analogy_run r set status='running',lease_token=:token,lease_until=clock_timestamp()+make_interval(secs=>:lease),started_at=clock_timestamp()
           from candidate c where r.job_id=c.job_id %s and not (%s) returning r.job_id,r.user_id)
          select jsonb_build_object('jobId',c.job_id,'userId',c.user_id,'noteId',j.note_id,'graphRevision',coalesce(j.graph_revision,0),'extractor',j.extractor)::text
          from claimed c join analysis_job j on j.id=c.job_id and j.user_id=c.user_id
          """.formatted(user==null?"":"and c.user_id=:user",ANALYZING),p);
    }
    /** 종료할 때 이 실행자가 놓은 실행을 바로 대기로 되돌린다(되돌린 횟수는 올리지 않는다). 그 사이 표시를 잃었으면 바꾸지 않는다. */
    public boolean requeue(UUID job,UUID user,UUID token) {
        return db.write("""
          update analysis_analogy_run set status='queued',lease_token=null,lease_until=null
          where job_id=:job and user_id=:user and status='running' and lease_token=:token
          """,Map.of("job",job,"user",user,"token",token))==1;
    }
    /** 선점하자마자 돌리지 않고 닫는다(skipped, 시작하지 않았으므로 끝난 시각은 시작 시각과 같다). 그 사이 표시를 잃었으면 바꾸지 않는다. */
    public boolean skip(UUID job,UUID user,UUID token,String reason) {
        return db.write("""
          update analysis_analogy_run set status='skipped',reason=:reason,finished_at=started_at,lease_token=null,lease_until=null
          where job_id=:job and user_id=:user and status='running' and lease_token=:token
          """,Map.of("job",job,"user",user,"token",token,"reason",reason))==1;
    }
    /** 살아 있다는 표시를 늘린다. 이미 끊겼거나 다른 실행자가 가져갔으면 false다. */
    public boolean heartbeat(UUID job,UUID user,UUID token) {
        return db.write("""
          update analysis_analogy_run set lease_until=clock_timestamp()+make_interval(secs=>:lease)
          where job_id=:job and user_id=:user and status='running' and lease_token=:token and lease_until>clock_timestamp()
          """,Map.of("job",job,"user",user,"token",token,"lease",LEASE_SECONDS))==1;
    }
    /** 이 실행자의 표시가 살아 있으면 그 행을 잠그고 true다(트랜잭션 끝까지 다른 실행자의 선점·노트 삭제가 이 행을 바꾸지 못한다). */
    public boolean lockLive(UUID job,UUID user,UUID token) {
        return db.one("""
          select to_jsonb(job_id)::text from analysis_analogy_run
          where job_id=:job and user_id=:user and status='running' and lease_token=:token and lease_until>clock_timestamp() for update
          """,Map.of("job",job,"user",user,"token",token))!=null;
    }
    /** 그 실행의 결과가 낡았는가: 노트의 더 새 작업이 성공했거나, 요청 노트가 지워졌거나 그 작업을 분석한 뒤 본문이 바뀌었다. */
    public boolean stale(UUID job,UUID user) {
        return db.one("select to_jsonb("+STALE+")::text",Map.of("job",job,"user",user)).asBoolean();
    }
    /** 노트마다 지금 본문의 SHA-256(지워진 노트는 없다). 그 사용자의 노트만 본다. */
    public Map<UUID,String> bodies(UUID user,java.util.Collection<UUID> notes) {
        var out=new java.util.HashMap<UUID,String>();
        if(notes.isEmpty()) return out;
        for(JsonNode row:db.rows("select jsonb_build_object('id',n.id,'sha',encode(sha256(convert_to(n.body,'UTF8')),'hex'))::text from note n where n.user_id=:user and n.id in (:notes)",
                Map.of("user",user,"notes",notes))) out.put(UUID.fromString(row.path("id").asString()),row.path("sha").asString());
        return out;
    }
    /** 끝난 모양을 적는다. {@link #lockLive}로 잠근 트랜잭션에서 부른다. 토큰은 모르면 null이다. */
    public void close(UUID job,UUID user,UUID token,String status,String reason,int queries,int candidates,int attempts,int cards,Long inputTokens,Long outputTokens,
            Instant started,Instant finished) {
        var p=new LinkedHashMap<String,Object>();
        p.put("job",job);p.put("user",user);p.put("token",token);p.put("status",status);p.put("reason",reason);p.put("queries",queries);p.put("candidates",candidates);
        p.put("attempts",attempts);p.put("cards",cards);p.put("input",inputTokens);p.put("output",outputTokens);p.put("started",started);p.put("finished",finished);
        db.write("""
          update analysis_analogy_run set status=:status,reason=:reason,queries=:queries,candidates=:candidates,attempts=:attempts,cards=:cards,
           input_tokens=:input,output_tokens=:output,started_at=:started,finished_at=:finished,lease_token=null,lease_until=null
          where job_id=:job and user_id=:user and status='running' and lease_token=:token
          """,p);
    }
    /**
     * 시간 초과로 카드 없이 끝난 실행을 닫지 않고 대기로 되돌린다(docs #85). {@link #lockLive}로 잠근 트랜잭션에서 부른다. 이미 limit번 되돌린 행은 바꾸지 않고 false다.
     * 실행 기록의 수·토큰·표시가 끊겨 되돌린 횟수는 처음으로 돌리고 timeout_retries를 올리며, 대기 시각을 지금으로 써 줄의 맨 뒤에 세운다.
     * 그 작업의 새 흐름 단계 기록(stage_key "analogy:...")도 지운다. 단계 기록은 작업과 단계 이름으로 남아 그 사이 후보나 주제 목록이 달라진 같은 단계의 요청과 부딪히고,
     * 시간 초과로 끊긴 단계에는 재전송 횟수가 쌓여 있다. 내용이 같은 단계의 결과는 analogy_memo에 남아 다시 쓴다(V31의 일회성 보정과 같은 모양).
     */
    public boolean retryTimeout(UUID job,UUID user,UUID token,int limit) {
        if(db.write("""
          update analysis_analogy_run set status='queued',reason=null,started_at=null,finished_at=null,lease_token=null,lease_until=null,
           queries=0,candidates=0,attempts=0,cards=0,input_tokens=null,output_tokens=null,requeues=0,timeout_retries=timeout_retries+1,queued_at=clock_timestamp()
          where job_id=:job and user_id=:user and status='running' and lease_token=:token and timeout_retries<:limit
          """,Map.of("job",job,"user",user,"token",token,"limit",limit))!=1) return false;
        db.write("delete from analysis_stage where job_id=:job and user_id=:user and stage_key like :prefix",Map.of("job",job,"user",user,"prefix","analogy:%"));
        return true;
    }
    /**
     * 그 작업의 추천 실행 상태(queued·running·completed·partial·skipped·failed). 실행 기록이 없으면 null이다.
     * 공개 응답의 analogyStatus는 queued·running이면 pending, 끝난 상태면 completed다(api/rules.md "추천 실행 줄"). 플래그는 부르는 쪽이 본다.
     */
    public String status(UUID user,UUID job) {
        JsonNode row=db.one("select to_jsonb(status)::text from analysis_analogy_run where job_id=:job and user_id=:user",Map.of("job",job,"user",user));
        return row==null?null:row.asString();
    }
}
