package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
public class AnalysisInvalidationRepository {
    private final AnalysisStore db;
    public AnalysisInvalidationRepository(AnalysisStore db) { this.db=db; }
    public void policyChanged(UUID user) {
        List<UUID> ids=db.rows("select to_jsonb(id)::text from note where user_id=:user order by id",Map.of("user",user)).stream().map(n->UUID.fromString(n.asString())).toList();
        invalidate(user,ids,true);
        db.write("update analysis_result set freshness='stale' where user_id=:user and freshness='current'",Map.of("user",user));
    }
    /** 인용한 근거 문장이 현재 본문에 글자 그대로 없거나 노트가 삭제되면 evidence_lost. 문장을 되돌려도 복원하지 않는다. */
    public void evidenceChanged(UUID user,UUID note,boolean deleted) {
        db.write("""
          update analysis_result set freshness='evidence_lost' where user_id=:user and freshness<>'evidence_lost' and id in(
           select e.result_id from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
            left join note n on n.id=s.original_note_id and n.user_id=s.user_id
           where e.user_id=:user and s.original_note_id=:note and (:deleted=true or n.id is null or strpos(n.body,e.quote)=0))
          """,Map.of("user",user,"note",note,"deleted",deleted));
        propagate(user);
    }
    /** 노트를 지우면 그 노트를 인용한 결과는 evidence_lost다. 결과·답·검토 이력은 지우지 않는다(근거로 쓰인 노트의 삭제, #217). */
    public void evidenceDeleted(UUID user,List<UUID> notes) {
        if(notes.isEmpty()) return;
        db.write("""
          update analysis_result set freshness='evidence_lost' where user_id=:user and freshness<>'evidence_lost' and id in(
           select e.result_id from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
           where e.user_id=:user and s.original_note_id in (:notes))
          """,Map.of("user",user,"notes",notes));
        propagate(user);
    }
    /**
     * 지우는 노트가 요청한 작업. 노트가 지워져도 작업 행은 남으므로(V24) 대기·진행 중이면 여기서 끝내 worker가 받지 않게 한다.
     * 스냅숏이 아직 없는 작업도 요청 노트로 찾는다. 지운 노트는 다시 접수하지 않는다.
     * 비슷한 개념 결과와 연결형 카드는 검토 이력이 없어 예전처럼(작업이 함께 지워지던 때) 그 노트가 요청한 작업의 결과를 지운다. 그 작업의 대기·실행 중 추천 실행도
     * 여기서 닫는다(대기는 skipped, 실행 중은 partial, 이유 SUPERSEDED, 카드 0). 실행 중이던 추천 worker는 lease를 잃어 카드를 게시하지 못한다.
     * user_id가 없는 예전 작업(V3 이전)은 결과를 가질 수 없어 예전처럼 행을 지운다.
     */
    public void requesterDeleted(UUID user,List<UUID> notes) {
        if(notes.isEmpty()) return;
        var p=Map.of("user",user,"notes",notes);
        db.write("""
          update analysis_job j set status='failed',lifecycle_state='superseded',failure_code='STALE_INPUT',finished_at=clock_timestamp(),lease_token=null,lease_until=null
          where j.user_id=:user and j.note_id in (:notes)
           and (j.lifecycle_state in ('queued','running') or (j.lifecycle_state is null and j.status in ('pending','running')))
          """,p);
        db.write("""
          update analysis_analogy_run r set status=case when r.status='queued' then 'skipped' else 'partial' end,reason='SUPERSEDED',cards=0,
           started_at=coalesce(r.started_at,statement_timestamp()),
           finished_at=case when r.status='queued' then coalesce(r.started_at,statement_timestamp()) else greatest(statement_timestamp(),r.started_at) end,lease_token=null,lease_until=null
          from analysis_job j
          where r.status in ('queued','running') and r.user_id=:user and j.id=r.job_id and j.user_id=r.user_id and j.note_id in (:notes)
          """,p);
        db.write("""
          delete from analysis_result r where r.user_id=:user and r.kind in ('analogy','link')
           and exists(select 1 from analysis_job j where j.id=r.job_id and j.user_id=r.user_id and j.note_id in (:notes))
          """,p);
        db.write("delete from analysis_job j where j.user_id is null and j.note_id in (:notes) and exists(select 1 from note n where n.id=j.note_id and n.user_id=:user)",p);
    }
    /**
     * 지우는 노트의 글이 작업 행과 함께 남지 않게 한다(작업 행이 남는 V24 이후). 노트를 지울 때 {@link #requesterDeleted} 다음에 부른다.
     * <ul>
     *   <li>그 노트를 인용했거나 그 노트가 요청한 결과의 외부 지식 가운데 아직 AI를 부르지 않은 것(pending·running)을 지운다. 지운 노트의 근거 문장이 외부 AI로 나가지 않는다.</li>
     *   <li>그 노트의 스냅숏에서 나온 그래프 항목과, 결과의 근거가 가리키지 않는 사실을 지운다. 스냅숏 본문은 비운다.
     *       제목·해시와 결과 근거의 인용 문장(analysis_result_evidence.quote)은 남은 추천의 근거 소실 표시에 쓰므로 둔다.</li>
     * </ul>
     */
    public void deletedNoteText(UUID user,List<UUID> notes) {
        if(notes.isEmpty()) return;
        var p=Map.of("user",user,"notes",notes);
        db.write("""
          delete from recommendation_external_knowledge k where k.user_id=:user and k.status in ('pending','running') and (
           exists(select 1 from analysis_result_evidence e join analysis_snapshot s on s.id=e.snapshot_id and s.user_id=e.user_id
            where e.result_id=k.result_id and e.user_id=k.user_id and s.original_note_id in (:notes))
           or exists(select 1 from analysis_result r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id
            where r.id=k.result_id and r.user_id=k.user_id and j.note_id in (:notes)))
          """,p);
        db.write("""
          delete from analysis_graph_item g where g.user_id=:user
           and exists(select 1 from analysis_snapshot s where s.id=g.snapshot_id and s.user_id=g.user_id and s.original_note_id in (:notes))
          """,p);
        db.write("""
          delete from analysis_fact f where f.user_id=:user
           and exists(select 1 from analysis_snapshot s where s.id=f.snapshot_id and s.user_id=f.user_id and s.original_note_id in (:notes))
           and not exists(select 1 from analysis_result_evidence e where e.fact_id=f.id and e.user_id=f.user_id)
          """,p);
        db.write("update analysis_snapshot set body='' where user_id=:user and original_note_id in (:notes) and body<>''",p);
    }
    /** 같은 요청 노트의 더 새 분석이 성공하면 이전 작업의 결과는 stale이다. */
    public void supersededByNewerAnalysis(UUID user,UUID note,UUID job) {
        db.write("""
          update analysis_result r set freshness='stale' where r.user_id=:user and r.freshness='current' and r.job_id in(
           select j.id from analysis_job j where j.user_id=:user and j.note_id=:note and j.id<>:job
            and (j.created_at,j.id)<(select newer.created_at,newer.id from analysis_job newer where newer.id=:job and newer.user_id=:user))
          """,Map.of("user",user,"note",note,"job",job));
        propagate(user);
    }
    // 근거를 잃었거나 낡은 결과에 기대는 도출 결과는 자기 문장이 남아 있어도 stale이다.
    private void propagate(UUID user) {
        db.write("""
          with recursive affected(id) as (
           select id from analysis_result where user_id=:user and freshness<>'current'
           union select d.result_id from analysis_dependency d join affected a on a.id=d.depends_on_id where d.user_id=:user)
          update analysis_result set freshness='stale' where user_id=:user and freshness='current' and id in(select id from affected)
          """,Map.of("user",user));
    }
    // 그래프 revision은 결과 게시에서만 올린다. snapshot에 이 노트가 없는 실행 중 작업은 계속 진행한다.
    public void invalidate(UUID user,List<UUID> ids,boolean inputChanged) {
        if(ids.isEmpty()) return;
        var p=Map.of("user",user,"ids",ids);
        if(inputChanged) db.write("update note set input_revision=input_revision+1 where user_id=:user and id in (:ids)",p);
        db.write("update analysis_snapshot set freshness='stale' where user_id=:user and original_note_id in (:ids) and freshness='current'",p);
        // 결과의 freshness는 근거 문장 기준(evidenceChanged)과 새 분석 성공(supersededByNewerAnalysis)으로만 바뀐다.
        db.write("""
          with superseded as (update analysis_job j set status='failed',lifecycle_state='superseded',failure_code='STALE_INPUT',finished_at=clock_timestamp(),lease_token=null,lease_until=null
           where j.user_id=:user and j.lifecycle_state in ('queued','running') and exists(select 1 from analysis_snapshot s where s.job_id=j.id and s.user_id=:user and s.original_note_id in (:ids))
           returning j.note_id)
          """+AnalysisWorkRepository.RERUN_SUPERSEDED,p);
        db.write("update evidence_span set status='lost',lost_at=clock_timestamp() where user_id=:user and note_id in (:ids) and status='valid'",p);
        db.write("""
          with recursive lost(id) as (
           select r.id from relation r join concept c on c.id=r.source_concept_id and c.user_id=:user
            where exists(select 1 from relation_evidence re join evidence_span e on e.id=re.evidence_span_id and e.user_id=:user where re.relation_id=r.id and e.note_id in (:ids))
           union select rv.relation_id from candidate_step cs join lost l on l.id=cs.relation_id
            join candidate c on c.id=cs.candidate_id and c.user_id=:user join review rv on rv.candidate_id=c.id where rv.relation_id is not null)
          update relation set status='evidence_lost',updated_at=clock_timestamp() where id in(select id from lost)
          """,p);
        db.write("""
          update candidate c set status='withdrawn',updated_at=clock_timestamp() where c.user_id=:user and c.status='open'
           and (exists(select 1 from candidate_claim cl join evidence_span e on e.id=cl.evidence_span_id and e.user_id=:user where cl.candidate_id=c.id and e.note_id in (:ids))
            or exists(select 1 from candidate_step s join relation r on r.id=s.relation_id where s.candidate_id=c.id and r.status='evidence_lost'))
          """,p);
    }
}
