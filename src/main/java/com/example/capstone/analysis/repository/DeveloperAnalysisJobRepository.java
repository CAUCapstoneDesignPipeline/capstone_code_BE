package com.example.capstone.analysis.repository;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 개발자 대시보드용 분석 작업 기록 조회. 모든 사용자의 작업을 본다.
 * 노트 본문, 근거 문장, AI 요청·응답 원문, error_message는 투영하지 않는다.
 * 노트 제목과 카드(짝 노트 제목·결론 앞부분)는 요청한 개발자(:viewer) 자신의 작업일 때만 준다.
 */
@Repository
public class DeveloperAnalysisJobRepository {
    private static final String SUMMARY = """
        'id',j.id,'user',jsonb_build_object('id',u.id,'email',u.email),'noteId',j.note_id,
        'noteTitle',case when j.user_id=:viewer then n.title end,'noteVersion',j.note_version,
        'status',j.status,'lifecycleState',j.lifecycle_state,'failureCode',j.failure_code,'attempt',j.attempt,
        'createdAt',j.created_at,'retractedAt',j.retracted_at,'startedAt',j.started_at,'finishedAt',j.finished_at,
        'durationMs',case when j.started_at is not null and j.finished_at is not null
          then (extract(epoch from j.finished_at-j.started_at)*1000)::bigint end
        """;
    private static final String FROM = """
        from analysis_job j join note n on n.id=j.note_id join app_user u on u.id=n.user_id
        """;
    /** RecommendationRepository의 추천 카드 조건과 같다. */
    private static final String RECOMMENDABLE = "r.kind not in ('analogy','link') and r.derivation_status='conclusion' and r.soundness='sound' and coalesce(r.detail->>'hypothesis','false')='false' and r.review_status<>'rejected'";

    private final AnalysisStore db;

    public DeveloperAnalysisJobRepository(AnalysisStore db) {
        this.db = db;
    }

    public List<JsonNode> list(UUID viewer, String status, Instant from, Instant to, UUID note, int limit) {
        var sql = new StringBuilder("select jsonb_build_object(").append(SUMMARY).append(")::text ").append(FROM).append(" where true");
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("viewer", viewer);
        if (status != null) {
            sql.append(" and j.status=:status");
            parameters.put("status", status);
        }
        if (from != null) {
            sql.append(" and j.created_at>=:from");
            parameters.put("from", from);
        }
        if (to != null) {
            sql.append(" and j.created_at<:to");
            parameters.put("to", to);
        }
        if (note != null) {
            sql.append(" and j.note_id=:note");
            parameters.put("note", note);
        }
        sql.append(" order by j.created_at desc,j.id desc limit :limit");
        parameters.put("limit", limit);
        return db.rows(sql.toString(), parameters);
    }

    /** owner는 요청한 개발자 자신의 작업인지다. 응답에는 싣지 않는다. */
    public JsonNode job(UUID viewer, UUID job) {
        return db.one("select jsonb_build_object(" + SUMMARY + ",'extractor',j.extractor,'deadline',j.deadline,'owner',j.user_id=:viewer)::text "
                + FROM + " where j.id=:job", Map.of("viewer", viewer, "job", job));
    }

    /** 응답 원문 대신 완료 여부만 준다. 호출이 끝나지 않은 단계는 응답 자리에 _pending 표시가 남는다. */
    public List<JsonNode> stages(UUID job) {
        return db.rows("""
            select jsonb_build_object('stageKey',st.stage_key,'operation',st.operation,'attempts',st.attempts,'durationMs',st.duration_ms,
             'completed',not jsonb_exists(st.response,'_pending'),'createdAt',st.created_at)::text
            from analysis_stage st where st.job_id=:job order by st.created_at,st.id
            """, Map.of("job", job));
    }

    /**
     * 입력 노트별 사실 추출 캐시 사용 여부. 캐시를 쓰면 이 작업에 FACTS 단계 행이 생기지 않으므로
     * 저장된 사실의 provenance.cacheHit과 이 작업의 FACTS 응답으로 판단하고, 둘 다 없으면 null이다.
     */
    public List<JsonNode> inputs(UUID job) {
        return db.rows("""
            select jsonb_build_object('noteId',s.original_note_id,'factsCacheHit',
             case when exists(select 1 from analysis_fact f where f.user_id=s.user_id and f.snapshot_id=s.id and f.provenance->>'cacheHit'='true') then true
              when exists(select 1 from analysis_fact f where f.user_id=s.user_id and f.snapshot_id=s.id and f.provenance->>'cacheHit'='false')
               or exists(select 1 from analysis_stage st where st.user_id=s.user_id and st.job_id=s.job_id and st.operation='FACTS'
                and st.response->'context'->>'noteId'=s.original_note_id::text) then false end)::text
            from analysis_snapshot s where s.job_id=:job order by s.original_note_id
            """, Map.of("job", job));
    }

    public JsonNode results(UUID job) {
        return db.one("""
            select jsonb_build_object('total',(select count(*) from analysis_result r where r.job_id=:job and r.kind not in ('analogy','link')),
             'recommendable',(select count(*) from analysis_result r where r.job_id=:job and %s),
             'feedback',(select jsonb_build_object('understood',count(*) filter(where f.action='understood'),
               'known',count(*) filter(where f.action='known'),'confused',count(*) filter(where f.action='confused'))
              from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id where r.job_id=:job and r.kind not in ('analogy','link')))::text
            """.formatted(RECOMMENDABLE), Map.of("job", job));
    }

    /**
     * 비슷한 개념 추천 흐름의 실행 기록. 실행을 만든 작업에만 행이 있어 없으면 null이다. 토큰은 알 수 없으면 null이다.
     * 대기(queued)·실행 중(running)이면 끝난 시각이 아직 없어 durationMs는 0이다(skipped와 같다. 계약 DeveloperAnalogyRun).
     */
    public JsonNode analogy(UUID job) {
        return db.one("""
            select jsonb_build_object('status',a.status,'reason',a.reason,'queries',a.queries,'candidates',a.candidates,
             'attempts',a.attempts,'cards',a.cards,
             'durationMs',case when a.status in ('skipped','queued','running') then 0 else (extract(epoch from a.finished_at-a.started_at)*1000)::bigint end,
             'inputTokens',a.input_tokens,'outputTokens',a.output_tokens,
             'queuedAt',a.queued_at,'startedAt',a.started_at,'finishedAt',a.finished_at,
             'feedback',(select jsonb_build_object('understood',count(*) filter(where f.action='understood'),
               'known',count(*) filter(where f.action='known'),'confused',count(*) filter(where f.action='confused'))
              from recommendation_feedback f join analysis_result r on r.id=f.result_id and r.user_id=f.user_id
              where r.job_id=a.job_id and r.kind='analogy'))::text
            from analysis_analogy_run a where a.job_id=:job
            """, Map.of("job", job));
    }

    /**
     * 연결형 카드 실행 기록. 실행을 줄에 넣은 작업에만 행이 있어 없으면 null이다. 토큰은 알 수 없으면 null이다.
     * calls는 카드 만들기를 부른 시각이며 부른 순이다.
     */
    public JsonNode link(UUID job) {
        return db.one("""
            select jsonb_build_object('status',l.status,'reason',l.reason,'queuedAt',l.queued_at,'startedAt',l.started_at,'finishedAt',l.finished_at,
             'sentences',l.sentences,'candidates',l.candidates,'useful',l.useful,'attempts',l.attempts,'cards',l.cards,'held',l.held,'known',l.known,
             'heldReasons',l.held_reasons,'inputTokens',l.input_tokens,'outputTokens',l.output_tokens,
             'calls',coalesce((select jsonb_agg(c.called_at order by c.called_at,c.id) from analysis_link_call c where c.job_id=l.job_id),'[]'::jsonb))::text
            from analysis_link_run l where l.job_id=:job
            """, Map.of("job", job));
    }

    /**
     * 이 작업이 저장한 카드: 새 결론(추천 대상인 결과), 비슷한 개념, 연결형 순이고 종류마다 저장 순(created_at, id)이다.
     * 결론(비슷한 개념이면 공통 발상)은 앞 80 코드 포인트만 준다. 짝 노트 제목은 노트의 지금 제목이고, 짝이 없거나 지워졌으면 null이다.
     * 새 결론의 짝은 추천 카드의 근거 b와 같게 고른다(RecommendationRepository의 SIDES). 비슷한 개념·연결형은 요청 노트가 아닌 쪽이다.
     * 노트 소유자 확인은 서비스가 한다.
     */
    public List<JsonNode> cards(UUID job) {
        return db.rows("""
            select c.v::text from (
             select 0 k,r.created_at,r.id,jsonb_build_object('kind','conclusion','otherNoteTitle',
               (select n.title from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
                 join note n on n.id=s.original_note_id and n.user_id=s.user_id
                where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise') and s.original_note_id<>pa.note
                order by s.original_note_id,e.start_offset,e.end_offset,e.id limit 1),
               'conclusion',left(r.conclusion,80),'createdAt',r.created_at) v
             from analysis_result r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id
              left join lateral(select s.original_note_id note from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
                where e.result_id=r.id and e.user_id=r.user_id and (r.kind<>'derivation' or e.claim_ref='premise')
                order by (s.original_note_id=j.note_id) desc,s.original_note_id limit 1) pa on true
             where r.job_id=:job and %s
             union all
             select 1,r.created_at,r.id,jsonb_build_object('kind','analogy','otherNoteTitle',n.title,'conclusion',left(r.conclusion,80),'createdAt',r.created_at)
             from analysis_result r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id
              join analysis_analogy x on x.result_id=r.id and x.user_id=r.user_id
              left join note n on n.user_id=r.user_id and n.id=case when x.b_note_id=j.note_id then x.a_note_id else x.b_note_id end
             where r.job_id=:job and r.kind='analogy'
             union all
             select 2,r.created_at,r.id,jsonb_build_object('kind','link','otherNoteTitle',n.title,'conclusion',left(r.conclusion,80),'createdAt',r.created_at)
             from analysis_result r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id
              join analysis_link x on x.result_id=r.id and x.user_id=r.user_id
              left join note n on n.user_id=r.user_id and n.id=case when x.b_note_id=j.note_id then x.a_note_id else x.b_note_id end
             where r.job_id=:job and r.kind='link'
            ) c order by c.k,c.created_at,c.id
            """.formatted(RECOMMENDABLE), Map.of("job", job));
    }
}
