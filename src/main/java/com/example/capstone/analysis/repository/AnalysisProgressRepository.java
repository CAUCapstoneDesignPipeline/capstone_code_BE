package com.example.capstone.analysis.repository;

import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import com.example.capstone.analysis.dto.response.AnalysisProgressResponse;

/**
 * 분석 진행 현황을 노트 단위로 센다. 읽기 전용이며 작업을 만들거나 바꾸지 않는다. 조회는 모두 토큰의 사용자 노트로만 좁힌다.
 * 노트 하나는 아래 순서로 먼저 걸린 한 곳에만 센다.
 * <ol>
 *   <li>analyzed: 지금 version을 본 성공한 작업이 있다(다시 도는 작업이 있어도 센다)</li>
 *   <li>running: 도는 작업이 있다</li>
 *   <li>waiting: 대기 중인 작업이 있다(queue_class가 batch인 작업 포함)</li>
 *   <li>failed: 지금 version에 대한 가장 최근 작업이 실패·시간 초과·취소로 끝났다(대체된 작업은 실패가 아니다)</li>
 *   <li>excluded: 본문이 비었거나(공백뿐 포함) 50,000자를 넘는다</li>
 * </ol>
 */
@Repository
public class AnalysisProgressRepository {
    /** 본문이 50,000자(코드 포인트)를 넘으면 분석 요청이 거절되므로(AnalysisWorkService) 같은 값으로 가른다. */
    private static final String BUCKETS="""
        select case
          when exists(select 1 from analysis_job j where j.note_id=n.id and j.note_version=n.version and j.lifecycle_state='succeeded') then 'analyzed'
          when exists(select 1 from analysis_job j where j.note_id=n.id and j.lifecycle_state='running') then 'running'
          when exists(select 1 from analysis_job j where j.note_id=n.id and j.lifecycle_state='queued') then 'waiting'
          when coalesce((select coalesce(j.lifecycle_state,j.status) in ('failed','cancelled') from analysis_job j
                          where j.note_id=n.id and j.note_version=n.version order by j.created_at desc,j.id desc limit 1),false) then 'failed'
          when n.body ~ '^\\s*$' or char_length(n.body)>50000 then 'excluded'
          else 'untouched' end bucket
        from note n where n.user_id=:user
        """;
    private final AnalysisStore db;
    public AnalysisProgressRepository(AnalysisStore db) { this.db=db; }
    public AnalysisProgressResponse progress(UUID user) {
        JsonNode row=db.one("select jsonb_build_object('noteCount',count(*),"
                +"'analyzedCount',count(*) filter(where bucket='analyzed'),'runningCount',count(*) filter(where bucket='running'),"
                +"'waitingCount',count(*) filter(where bucket='waiting'),'failedCount',count(*) filter(where bucket='failed'),"
                +"'excludedCount',count(*) filter(where bucket='excluded'))::text from ("+BUCKETS+") buckets",Map.of("user",user));
        return new AnalysisProgressResponse(row.path("noteCount").asInt(),row.path("analyzedCount").asInt(),row.path("runningCount").asInt(),
                row.path("waitingCount").asInt(),row.path("failedCount").asInt(),row.path("excludedCount").asInt());
    }
}
