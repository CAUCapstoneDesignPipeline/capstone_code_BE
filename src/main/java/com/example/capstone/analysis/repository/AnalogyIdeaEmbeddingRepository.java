package com.example.capstone.analysis.repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/** 공통 발상 임베딩의 채우기와 재시도. 결과를 지우면 파생 벡터도 함께 지워진다. */
@Repository
public class AnalogyIdeaEmbeddingRepository {
    public static final String PROFILE = "embeddings-bge-m3-1";
    public static final int DIMENSIONS = 1024;
    private final AnalysisStore db;

    public AnalogyIdeaEmbeddingRepository(AnalysisStore db) {
        this.db = db;
    }

    /** 같은 벡터를 여러 worker가 채우지 않도록 HTTP 마감보다 긴 재시도 간격을 먼저 커밋한다. */
    public JsonNode claim(Collection<UUID> users) {
        var parameters = new HashMap<String,Object>(Map.of("profile", PROFILE, "dimensions", DIMENSIONS));
        if (users != null) parameters.put("users", users);
        return db.one("""
            with picked as (
              select g.result_id,r.conclusion,r.user_id,r.job_id,g.a_note_id,g.a_note_version,
                     coalesce(j.input_revision,0) input_revision,coalesce(j.graph_revision,0) graph_revision
              from analysis_analogy g
              join analysis_result r on r.id=g.result_id and r.user_id=g.user_id
              join analysis_job j on j.id=g.job_id and j.user_id=g.user_id
              left join analysis_analogy_idea_embedding e
                on e.result_id=g.result_id and e.profile=:profile and e.dimensions=:dimensions
              where g.a_note_id is not null and g.b_note_id is not null
                and char_length(r.conclusion) between 1 and 2000
                and e.embedding is null and (e.retry_at is null or e.retry_at<=statement_timestamp())
            """ + (users == null ? "" : " and r.user_id in (:users) ") + """
              order by r.created_at,r.id
              limit 1 for key share of g skip locked
            ), reserved as (
              insert into analysis_analogy_idea_embedding as e(result_id,profile,dimensions,retry_at)
                select result_id,:profile,:dimensions,statement_timestamp()+interval '3 minutes' from picked
              on conflict (result_id,profile,dimensions) do update set retry_at=excluded.retry_at
                where e.embedding is null and e.retry_at<=statement_timestamp()
              returning result_id
            )
            select jsonb_build_object('resultId',p.result_id,'idea',p.conclusion,'userId',p.user_id,'jobId',p.job_id,
                'noteId',p.a_note_id,'noteVersion',p.a_note_version,'inputRevision',p.input_revision,'graphRevision',p.graph_revision)::text
            from picked p join reserved using(result_id)
            """, parameters);
    }

    public void store(UUID result, float[] embedding) {
        db.write("""
            update analysis_analogy_idea_embedding e set embedding = array(
              select cast(value as real) from jsonb_array_elements_text(cast(:vector as jsonb))
            )
            from analysis_analogy g
            where e.result_id=:result and e.profile=:profile and e.dimensions=:dimensions and e.embedding is null
              and g.result_id=e.result_id and g.a_note_id is not null and g.b_note_id is not null
            """, Map.of("result", result, "profile", PROFILE, "dimensions", DIMENSIONS, "vector", db.json(embedding)));
    }
}
