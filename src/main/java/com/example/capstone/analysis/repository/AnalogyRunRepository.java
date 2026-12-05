package com.example.capstone.analysis.repository;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** 비슷한 개념 추천 흐름의 실행 기록(analysis_analogy_run)과, 흐름이 다른 분석 작업에 양보할지 보는 조회. */
@Repository
public class AnalogyRunRepository {
    /** worker가 선점할 수 있는 대기 작업(claim과 같은 조건)이나 다시 요청된 노트. */
    private static final String WAITING="""
        select to_jsonb(exists(select 1 from analysis_job j where j.user_id is not null and j.deadline>clock_timestamp() and j.attempt<3
          and (j.lifecycle_state='queued' or (j.lifecycle_state='running' and j.lease_until<clock_timestamp())) %s)
         or exists(select 1 from note n where n.analysis_rerequested %s))::text
        """;
    private final AnalysisStore db;
    public AnalogyRunRepository(AnalysisStore db) { this.db=db; }

    /** 이 작업과 그 요청 노트를 빼고 기다리는 분석 작업이 있는지. */
    public boolean waiting(UUID job,UUID note) {
        return db.one(WAITING.formatted("and j.id<>:job","and n.id<>:note"),Map.of("job",job,"note",note)).asBoolean();
    }
    /** 기다리는 분석 작업이 있는지(한가할 때 채우기). */
    public boolean waiting() { return db.one(WAITING.formatted("",""),Map.of()).asBoolean(); }

    /** 작업당 한 행. 같은 작업을 다시 선점해 흐름을 다시 돌았으면 마지막 실행으로 바꾼다. 토큰은 모르면 null이다. */
    public void record(UUID job,UUID user,String status,String reason,int queries,int candidates,int attempts,int cards,Long inputTokens,Long outputTokens,Instant started,Instant finished) {
        var p=new LinkedHashMap<String,Object>();
        p.put("job",job);p.put("user",user);p.put("status",status);p.put("reason",reason);p.put("queries",queries);p.put("candidates",candidates);
        p.put("attempts",attempts);p.put("cards",cards);p.put("input",inputTokens);p.put("output",outputTokens);p.put("started",started);p.put("finished",finished);
        db.write("""
          insert into analysis_analogy_run(job_id,user_id,status,reason,queries,candidates,attempts,cards,input_tokens,output_tokens,started_at,finished_at)
          values(:job,:user,:status,:reason,:queries,:candidates,:attempts,:cards,:input,:output,:started,:finished)
          on conflict(job_id) do update set status=excluded.status,reason=excluded.reason,queries=excluded.queries,candidates=excluded.candidates,
           attempts=excluded.attempts,cards=excluded.cards,input_tokens=excluded.input_tokens,output_tokens=excluded.output_tokens,
           started_at=excluded.started_at,finished_at=excluded.finished_at
          where analysis_analogy_run.user_id=excluded.user_id
          """,p);
    }
}
