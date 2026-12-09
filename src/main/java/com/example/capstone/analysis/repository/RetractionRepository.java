package com.example.capstone.analysis.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** 노트 삭제의 분석 정리(#269). 노트를 지우는 트랜잭션에서 {@link com.example.capstone.analysis.service.RetractionService}가 노트 행을 지우기 전에 부른다. */
@Repository
public class RetractionRepository {
    private final AnalysisStore db;
    public RetractionRepository(AnalysisStore db) { this.db=db; }

    /** 지울 노트(모두 user의 것)가 요청한 성공 작업을 물린 작업으로 표시하고 새로 물린 작업 수를 준다. */
    public int markJobs(UUID user,List<UUID> notes) {
        if(notes.isEmpty()) return 0;
        return db.write("""
          update analysis_job j set retracted_at=statement_timestamp()
          where j.user_id=:user and j.note_id in (:notes) and j.status='succeeded' and j.retracted_at is null
          """,Map.of("user",user,"notes",notes));
    }

    /**
     * 지울 노트의 개념을 거쳐 묶인 다른 노트의 개념을 푼다. 개념 합치기는 작업 안의 모든 노트 개념을 한데 놓고 묶으므로,
     * 지울 노트의 개념과 같은 뿌리(value.id)를 가진 다른 노트의 개념 항목은 그 노트를 거쳐 묶였을 수 있다.
     * 그런 항목은 뿌리를 노트마다 새 id(뿌리와 스냅숏으로 정한 UUID)로 바꾸고 aliases를 그 id 하나로 둔다. 같은 스냅숏의 관계 끝점도 같은 id로 바꾼다.
     * 같은 노트 안에서 같은 뿌리를 가진 개념은 계속 묶여 있고, 그 묶음 안의 노트 사이 합치기는 지울 노트를 거치지 않았어도 함께 풀린다.
     * 지울 노트의 그래프 항목은 아직 남아 있을 때 부른다(그 뒤에 {@link AnalysisInvalidationRepository#deletedNoteText}가 지운다). 바꾼 항목 수를 준다.
     */
    public int splitMerges(UUID user,List<UUID> notes) {
        if(notes.isEmpty()) return 0;
        var p=Map.of("user",user,"notes",notes);
        // 받아들인 지식(origin=generated)은 aliases가 없고 노트마다 같은 id를 쓰는 것이 합치기가 아니므로 뿌리로 세지도, 바꾸지도 않는다.
        int concepts=db.write(GONE+"""
          update analysis_graph_item g set value=g.value||jsonb_build_object('id',md5((g.value->>'id')||':'||g.snapshot_id)::uuid,'aliases',jsonb_build_array(md5((g.value->>'id')||':'||g.snapshot_id)::uuid))
          from analysis_snapshot s
          where g.user_id=:user and g.kind='concept' and jsonb_typeof(g.value->'aliases')='array'
           and s.id=g.snapshot_id and s.user_id=g.user_id and s.job_id=g.job_id and s.original_note_id not in (:notes)
           and exists(select 1 from gone where gone.job_id=g.job_id and gone.root=g.value->>'id')
          """,p);
        int relations=db.write(GONE+"""
          update analysis_graph_item g set value=jsonb_set(jsonb_set(g.value,'{source,id}',
            case when exists(select 1 from gone where gone.job_id=g.job_id and gone.root=g.value#>>'{source,id}') then to_jsonb(md5((g.value#>>'{source,id}')||':'||g.snapshot_id)::uuid) else g.value#>'{source,id}' end),
            '{target,id}',
            case when exists(select 1 from gone where gone.job_id=g.job_id and gone.root=g.value#>>'{target,id}') then to_jsonb(md5((g.value#>>'{target,id}')||':'||g.snapshot_id)::uuid) else g.value#>'{target,id}' end)
          from analysis_snapshot s
          where g.user_id=:user and g.kind='relation'
           and s.id=g.snapshot_id and s.user_id=g.user_id and s.job_id=g.job_id and s.original_note_id not in (:notes)
           and exists(select 1 from gone where gone.job_id=g.job_id and gone.root in (g.value#>>'{source,id}',g.value#>>'{target,id}'))
          """,p);
        return concepts+relations;
    }
    /** 지울 노트의 스냅숏에 있는 합친 개념의 뿌리와 그 작업. 두 update가 같은 기준을 쓴다(지울 노트의 항목은 바꾸지 않으므로 앞 update 뒤에도 같다). */
    private static final String GONE="""
          with gone as(select distinct g.job_id,g.value->>'id' root from analysis_graph_item g
           join analysis_snapshot s on s.id=g.snapshot_id and s.user_id=g.user_id and s.job_id=g.job_id
           where g.user_id=:user and g.kind='concept' and jsonb_typeof(g.value->'aliases')='array' and s.original_note_id in (:notes) and g.value->>'id' is not null)
          """;
}
