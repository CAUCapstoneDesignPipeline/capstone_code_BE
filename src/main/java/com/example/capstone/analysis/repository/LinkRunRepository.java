package com.example.capstone.analysis.repository;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 연결형 카드의 실행 줄(analysis_link_run, docs #92). 비슷한 개념의 실행 줄(AnalogyRunRepository)과 같은 모양이다. 분석 작업이 일반 결과를 게시할 때 대기(queued) 행을 만들고,
 * 연결형 카드 worker가 오래된 순으로 하나씩 실행 중(running)으로 바꿔 살아 있다는 표시(lease)를 남기며 돌린 뒤 끝난 상태로 닫는다.
 * 선점은 일반 분석과 비슷한 개념이 먼저다: 기다리거나 도는 분석 작업, 대기·실행 중인 비슷한 개념 실행이 있으면 집지 않는다.
 * 모든 쓰기는 그 행의 user_id 범위이고, 실행 중 행은 lease_token이 같을 때만 바꾼다.
 */
@Repository
public class LinkRunRepository {
    /** 살아 있다는 표시의 길이. worker가 heartbeat 간격(기본 10초)마다 늘린다. */
    public static final int LEASE_SECONDS=60;
    /**
     * 연결형 카드보다 먼저 돌 일이 있는지: 분석 worker가 선점할 대기 작업이나 표시가 끊긴 실행 중 작업(AnalogyRunRepository.WAITING과 같은 조건),
     * 살아 있는 실행 중 분석 작업, 이어 실행을 기다리는 노트, 대기·실행 중인 비슷한 개념 실행.
     */
    private static final String AHEAD="""
        exists(select 1 from analysis_job j where j.user_id is not null and ((j.lifecycle_state='running' and j.lease_until>clock_timestamp())
          or (j.deadline>clock_timestamp() and j.attempt<3 and (j.lifecycle_state='queued' or (j.lifecycle_state='running' and j.lease_until<clock_timestamp())))))
         or exists(select 1 from note n where n.analysis_rerequested)
         or exists(select 1 from analysis_analogy_run a where a.status in ('queued','running'))
        """;
    private final AnalysisStore db;
    public LinkRunRepository(AnalysisStore db) { this.db=db; }

    /** 분석 작업이 일반 결과를 게시하는 트랜잭션에서 그 작업의 대기 행을 만든다. 작업당 한 행이다. */
    public void enqueue(UUID job,UUID user) {
        db.write("insert into analysis_link_run(job_id,user_id,status,queued_at) values(:job,:user,'queued',clock_timestamp()) on conflict(job_id) do nothing",
                Map.of("job",job,"user",user));
    }
    /** 같은 노트의 더 오래된 작업의 대기 행을 skipped·SUPERSEDED로 닫는다(한 노트의 대기 행은 가장 새 것 하나만 남긴다). job은 방금 성공한 작업이다. */
    public int supersedeQueued(UUID user,UUID note,UUID job) {
        return db.write("""
          update analysis_link_run r set status='skipped',reason='SUPERSEDED',started_at=coalesce(r.started_at,statement_timestamp()),
           finished_at=coalesce(r.started_at,statement_timestamp()),lease_token=null,lease_until=null
          from analysis_job old,analysis_job newer
          where r.status='queued' and r.user_id=:user and old.id=r.job_id and old.user_id=r.user_id and old.note_id=:note
           and newer.id=:job and newer.user_id=:user and (old.created_at,old.id)<(newer.created_at,newer.id)
          """,Map.of("user",user,"note",note,"job",job));
    }
    /** AI 사용이 꺼져 대기 중인 실행과 표시가 끊긴 실행 중 행을 모두 skipped·reason으로 닫는다(계정을 가리지 않는다). 잠긴 행은 건너뛴다. */
    public int skipQueued(String reason) {
        return db.write("""
          with picked as (select job_id from analysis_link_run
           where status='queued' or (status='running' and lease_until<clock_timestamp()) for update skip locked)
          update analysis_link_run r set status='skipped',reason=:reason,started_at=coalesce(r.started_at,statement_timestamp()),
           finished_at=coalesce(r.started_at,statement_timestamp()),lease_token=null,lease_until=null
          from picked p where r.job_id=p.job_id
          """,Map.of("reason",reason));
    }
    /**
     * 다음 실행을 하나 선점한다. 여러 서버가 겹쳐도 실행 중인 연결형 카드 실행은 하나이도록 advisory lock으로 한 줄로 세운다.
     * (1) 표시가 끊긴 실행 중 행은 대기로 되돌리고 requeues를 올린다. 이미 limit번 되돌린 행은 failed·INTERNAL로 닫는다.
     * (2) 표시가 살아 있는 실행 중 행이 있거나 먼저 돌 일({@link #AHEAD})이 있으면 선점하지 않는다. (3) 가장 오래된 대기 행을 실행 중으로 바꾼다.
     * 돌려주는 값은 그 행과 작업의 요청 노트·그래프 revision이다. 선점할 것이 없으면 null이다.
     */
    public JsonNode claim(UUID token,int limit) {
        if(!db.one("select to_jsonb(pg_try_advisory_xact_lock(hashtext('analysis_link_run.claim')))::text",Map.of()).asBoolean()) return null;
        db.write("""
          update analysis_link_run set status='failed',reason='INTERNAL',cards=0,finished_at=greatest(clock_timestamp(),started_at),lease_token=null,lease_until=null
          where status='running' and lease_until<clock_timestamp() and requeues>=:limit
          """,Map.of("limit",limit));
        db.write("""
          update analysis_link_run set status='queued',requeues=requeues+1,lease_token=null,lease_until=null
          where status='running' and lease_until<clock_timestamp()
          """,Map.of());
        if(db.one("select to_jsonb(exists(select 1 from analysis_link_run where status='running') or "+AHEAD+")::text",Map.of()).asBoolean()) return null;
        return db.one("""
          with candidate as (select job_id,user_id from analysis_link_run where status='queued' order by queued_at,job_id for update skip locked limit 1),
          claimed as (update analysis_link_run r set status='running',lease_token=:token,lease_until=clock_timestamp()+make_interval(secs=>:lease),started_at=clock_timestamp()
           from candidate c where r.job_id=c.job_id returning r.job_id,r.user_id)
          select jsonb_build_object('jobId',c.job_id,'userId',c.user_id,'noteId',j.note_id,'graphRevision',coalesce(j.graph_revision,0))::text
          from claimed c join analysis_job j on j.id=c.job_id and j.user_id=c.user_id
          """,Map.of("token",token,"lease",LEASE_SECONDS));
    }
    /** 종료할 때 이 실행자가 놓은 실행을 바로 대기로 되돌린다(되돌린 횟수는 올리지 않는다). */
    public boolean requeue(UUID job,UUID user,UUID token) {
        return db.write("""
          update analysis_link_run set status='queued',lease_token=null,lease_until=null
          where job_id=:job and user_id=:user and status='running' and lease_token=:token
          """,Map.of("job",job,"user",user,"token",token))==1;
    }
    /** 선점하자마자 돌리지 않고 닫는다(skipped, 끝난 시각은 시작 시각과 같다). */
    public boolean skip(UUID job,UUID user,UUID token,String reason) {
        return db.write("""
          update analysis_link_run set status='skipped',reason=:reason,finished_at=started_at,lease_token=null,lease_until=null
          where job_id=:job and user_id=:user and status='running' and lease_token=:token
          """,Map.of("job",job,"user",user,"token",token,"reason",reason))==1;
    }
    /** 살아 있다는 표시를 늘린다. 이미 끊겼거나 다른 실행자가 가져갔으면 false다. */
    public boolean heartbeat(UUID job,UUID user,UUID token) {
        return db.write("""
          update analysis_link_run set lease_until=clock_timestamp()+make_interval(secs=>:lease)
          where job_id=:job and user_id=:user and status='running' and lease_token=:token and lease_until>clock_timestamp()
          """,Map.of("job",job,"user",user,"token",token,"lease",LEASE_SECONDS))==1;
    }
    /** 이 실행자의 표시가 살아 있으면 그 행을 잠그고 true다. */
    public boolean lockLive(UUID job,UUID user,UUID token) {
        return db.one("""
          select to_jsonb(job_id)::text from analysis_link_run
          where job_id=:job and user_id=:user and status='running' and lease_token=:token and lease_until>clock_timestamp() for update
          """,Map.of("job",job,"user",user,"token",token))!=null;
    }
    /** 카드 만들기를 부르기 직전에 호출 수를 하나 올린다(하루 한도가 이 합으로 센다). 표시를 잃었으면 false다. */
    public boolean countAttempt(UUID job,UUID user,UUID token) {
        return db.write("""
          update analysis_link_run set attempts=attempts+1
          where job_id=:job and user_id=:user and status='running' and lease_token=:token and lease_until>clock_timestamp()
          """,Map.of("job",job,"user",user,"token",token))==1;
    }
    /** 이 사용자가 오늘(한국 시간 자정부터) 부른 카드 만들기 수. */
    public int usedToday(UUID user) {
        JsonNode row=db.one("""
          select to_jsonb(coalesce(sum(attempts),0))::text from analysis_link_run
          where user_id=:user and started_at>=(date_trunc('day',clock_timestamp() at time zone 'Asia/Seoul') at time zone 'Asia/Seoul')
          """,Map.of("user",user));
        return row==null?0:row.asInt();
    }
    /** 끝난 모양을 적는다. {@link #lockLive}로 잠근 트랜잭션에서 부른다. attempts는 {@link #countAttempt}가 센 값을 그대로 둔다. */
    public void close(UUID job,UUID user,UUID token,String status,String reason,int sentences,int candidates,int useful,int cards,int held,int known,
            String heldReasons,Long inputTokens,Long outputTokens) {
        var p=new LinkedHashMap<String,Object>();
        p.put("job",job);p.put("user",user);p.put("token",token);p.put("status",status);p.put("reason",reason);p.put("sentences",sentences);p.put("candidates",candidates);
        p.put("useful",useful);p.put("cards",cards);p.put("held",held);p.put("known",known);p.put("reasons",heldReasons);p.put("input",inputTokens);p.put("output",outputTokens);
        db.write("""
          update analysis_link_run set status=:status,reason=:reason,sentences=:sentences,candidates=:candidates,useful=:useful,cards=:cards,held=:held,known=:known,
           held_reasons=cast(:reasons as jsonb),input_tokens=:input,output_tokens=:output,finished_at=greatest(clock_timestamp(),started_at),lease_token=null,lease_until=null
          where job_id=:job and user_id=:user and status='running' and lease_token=:token
          """,p);
    }
    /**
     * 그 작업의 연결형 카드 실행 상태(queued·running·completed·partial·skipped·failed). 실행 기록이 없으면 null이다.
     * 공개 응답의 linkStatus는 queued·running이면 pending, 끝난 상태면 completed다(analogyStatus와 같은 규칙). 플래그는 부르는 쪽이 본다.
     */
    public String status(UUID user,UUID job) {
        JsonNode row=db.one("select to_jsonb(status)::text from analysis_link_run where job_id=:job and user_id=:user",Map.of("job",job,"user",user));
        return row==null?null:row.asString();
    }
    /**
     * 이 노트가 근거인 답 대기 연결형 카드 수(노트당 빈자리 계산). 저장 모양은 저장소 쪽(LinkCardPublisher 구현)이 정하므로 여기서는 공통 표만 본다:
     * kind=link인 지금 결과 가운데 근거 스냅숏의 원래 노트가 이 노트이고 최종 답(이해함·알고 있던 내용)이 없는 것. 저장소가 생기기 전에는 0이다.
     */
    public int openCards(UUID user,UUID note) {
        JsonNode row=db.one("""
          select to_jsonb(count(*))::text from analysis_result r
          where r.user_id=:user and r.kind='link' and r.freshness='current'
           and exists(select 1 from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
             where e.result_id=r.id and e.user_id=r.user_id and s.original_note_id=:note)
           and not exists(select 1 from recommendation_feedback f where f.user_id=r.user_id and f.result_id=r.id and f.action in ('understood','known'))
          """,Map.of("user",user,"note",note));
        return row==null?0:row.asInt();
    }
}
