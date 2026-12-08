package com.example.capstone.analysis.repository;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 비슷한 개념 추천의 문단 색인(note_paragraph_index, note_paragraph). 모든 조회와 쓰기는 한 사용자의 노트로 한정한다.
 * 임베딩은 L2 정규화한 float32 little-endian 1,024개(bytea)다. 쓸 때와 같은 노트의 예전 임베딩을 옮길 때는 base64로 오가고,
 * 견줄 후보를 읽을 때는 bytea를 그대로 받는다.
 * 최상위 주제는 topic.parent_id를 따라 올라간 주제이고(재귀 CTE, PostgreSQL), 미분류 노트는 최상위 주제가 없다.
 */
@Repository
public class NoteParagraphRepository {
    private static final String ROOTS="""
        with recursive roots(id,root_id,root_name) as(
         select t.id,t.id,t.name from topic t where t.user_id=:user and t.parent_id is null
         union select c.id,r.root_id,r.root_name from topic c join roots r on c.parent_id=r.id where c.user_id=:user)
        """;
    /**
     * 견줄 후보 노트: 색인이 지금 본문·profile과 맞고 임베딩이 다 된 노트와 그 노트의 임베딩이 있는 문단 수(노트 id 순).
     * 문단 본문과 임베딩은 읽지 않는다.
     */
    private static final String CANDIDATE_NOTES=ROOTS+"""
        select jsonb_build_object('noteId',n.id,'rootId',r.root_id,'topicName',coalesce(r.root_name,'미분류'),'bodySha256',i.body_sha256,'paragraphs',c.count)::text
        from note n join note_paragraph_index i on i.note_id=n.id and i.user_id=n.user_id
         left join roots r on r.id=n.topic_id
         cross join lateral(select count(*) count from note_paragraph p where p.user_id=n.user_id and p.note_id=n.id and p.embedding is not null) c
        where n.user_id=:user and n.id<>:note and c.count>0 and i.status='ready'
         and i.segment_profile=:segment and i.embedding_profile=:embedding and char_length(n.body)<=50000
         and i.body_sha256=encode(sha256(convert_to(n.body,'UTF8')),'hex') and %s
        order by n.id
        """;
    private static final String FIELDS="""
        'id',p.id,'noteId',p.note_id,'ordinal',p.ordinal,'headingPath',p.heading_path,'text',p.body,'textSha256',p.text_sha256,
        'positionKey',p.position_key,'startOffset',p.start_offset,'endOffset',p.end_offset
        """;
    /**
     * 한가할 때 색인할 노트. 먼저 색인 상태만으로 거르고(본문을 읽지 않는다), 남은 노트만 길이를 본다. 길이는 바이트 수(본문을 풀지 않는다)로
     * 먼저 거르고, 50,000바이트를 넘고 200,000바이트(50,000자의 UTF-8 최대) 이하인 노트만 글자 수를 센다.
     * 사용자마다 최근에 고친 순으로 번호를 매겨 번호 순으로 주므로, 앞의 count개에 여러 사용자가 고르게 든다.
     * 대기·실행 중인 추천 실행의 요청 노트는 그 실행이 색인하므로 고르지 않는다(추천 worker와 같은 노트를 동시에 색인하지 않는다).
     */
    private static final String NEXT="""
        with todo as materialized(
         select n.id,n.user_id,n.updated_at from note n left join note_paragraph_index i on i.note_id=n.id and i.user_id=n.user_id
         where %s (i.note_id is null or i.note_version<>n.version or i.segment_profile<>:segment or i.embedding_profile<>:embedding
          or (i.status in ('pending','failed') and i.attempts<:attempts))
          and not exists(select 1 from analysis_analogy_run r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id
           where r.user_id=n.user_id and r.status in ('queued','running') and j.note_id=n.id)),
        fits as(select t.id,t.user_id,t.updated_at,row_number() over(partition by t.user_id order by t.updated_at desc,t.id) turn
         from todo t join note n on n.id=t.id and n.user_id=t.user_id
         where octet_length(n.body)<=50000 or (octet_length(n.body)<=200000 and char_length(n.body)<=50000))
        select jsonb_build_object('noteId',f.id,'userId',f.user_id)::text from fits f order by f.turn,f.updated_at desc,f.id limit :count
        """;
    /**
     * 추천 worker가 실행에 앞서 색인할 노트(docs #85): 그 사용자의 대기(queued) 추천 실행의 요청 노트 가운데 색인이 지금 본문과 맞게 끝나지 않은 것을 대기 순서로.
     * "끝남"은 흐름(AnalogyFlow)의 1단계가 AI를 부르지 않는 조건과 같다: 색인 상태가 지금 본문의 SHA-256·지금 profile로 나눈 것이고 failed가 아니며
     * (AnalogyIndexService.segmented), 임베딩이 없는 문단이 없다(AnalogyIndexService.missing). 흐름은 작업의 스냅숏 본문으로 보지만 스냅숏과 지금 본문이 다른
     * 실행은 낡은 것이라 그 전에 닫는다. 같은 본문·profile에서 연속 실패가 attempts번에 닿은 노트와 50,000자를 넘는 노트(NEXT와 같은 길이 조건)는 기다리지 않는다.
     * 스냅숏 본문은 50,000자 이하(CHECK)라 낡지 않은 실행의 노트가 길이에 걸리는 일은 없지만, 닫기와 이 조회 사이에 고쳐진 노트를 기다리지 않도록 둔다.
     */
    private static final String AHEAD="""
        select to_jsonb(n.id)::text
        from analysis_analogy_run r join analysis_job j on j.id=r.job_id and j.user_id=r.user_id join note n on n.id=j.note_id and n.user_id=r.user_id
         left join note_paragraph_index i on i.note_id=n.id and i.user_id=n.user_id
         cross join lateral(select encode(sha256(convert_to(n.body,'UTF8')),'hex') sha) b
        where r.user_id=:user and r.status='queued'
         and (octet_length(n.body)<=50000 or (octet_length(n.body)<=200000 and char_length(n.body)<=50000))
         and (i.note_id is null or i.body_sha256<>b.sha or i.segment_profile<>:segment or i.embedding_profile<>:embedding
          or (i.status='failed' or exists(select 1 from note_paragraph p where p.user_id=n.user_id and p.note_id=n.id and p.embedding is null)) and i.attempts<:attempts)
        order by r.queued_at,r.job_id limit 1
        """;
    private final AnalysisStore db;
    public NoteParagraphRepository(AnalysisStore db) { this.db=db; }

    /** 추천 worker가 실행에 앞서 색인할 그 사용자의 노트({@link #AHEAD}). 없으면 null이다. */
    public UUID ahead(UUID user,String segment,String embedding,int attempts) {
        JsonNode row=db.one(AHEAD,Map.of("user",user,"segment",segment,"embedding",embedding,"attempts",attempts));
        return row==null?null:UUID.fromString(row.asString());
    }

    /** 지금 노트. 분석 snapshot과 같은 모양(snapshotId 없음)에 그 사용자의 graphRevision을 더한다. 없거나 50,000자를 넘으면 null이다. */
    public JsonNode note(UUID user,UUID note) {
        return db.one("""
          select jsonb_build_object('noteId',n.id,'noteVersion',n.version,'inputRevision',n.input_revision,'title',n.title,'body',n.body,
           'topic',jsonb_build_object('id',n.topic_id,'name',coalesce(t.name,'미분류')),'graphRevision',u.graph_revision)::text
          from note n join app_user u on u.id=n.user_id left join topic t on t.id=n.topic_id and t.user_id=n.user_id
          where n.user_id=:user and n.id=:note and char_length(n.body)<=50000
          """,Map.of("user",user,"note",note));
    }
    public JsonNode index(UUID user,UUID note) {
        return db.one("select to_jsonb(i)::text from note_paragraph_index i where i.user_id=:user and i.note_id=:note",Map.of("user",user,"note",note));
    }
    /** 노트의 최상위 주제(id, name). 미분류이면 null이다. */
    public JsonNode root(UUID user,UUID note) {
        return db.one(ROOTS+"""
          select jsonb_build_object('id',r.root_id,'name',r.root_name)::text from note n join roots r on r.id=n.topic_id where n.user_id=:user and n.id=:note
          """,Map.of("user",user,"note",note));
    }

    /** 문단 하나의 임베딩 base64. 글(text_sha256)이 같은 예전 문단의 것이고, 같은 임베딩 profile로 만든 것만 준다. */
    public Map<String,String> embeddings(UUID user,UUID note,String embedding) {
        var out=new LinkedHashMap<String,String>();
        for(JsonNode row:db.rows("""
          select jsonb_build_object('hash',p.text_sha256,'embedding',encode(p.embedding,'base64'))::text
          from note_paragraph p join note_paragraph_index i on i.note_id=p.note_id and i.user_id=p.user_id
          where p.user_id=:user and p.note_id=:note and p.embedding is not null and i.embedding_profile=:embedding order by p.ordinal
          """,Map.of("user",user,"note",note,"embedding",embedding))) out.putIfAbsent(row.path("hash").asString(),row.path("embedding").asString());
        return out;
    }
    /**
     * 노트의 문단을 새 분할 결과로 바꾸고 색인 상태를 그 본문으로 맞춘다. rows는 id·ordinal·headingPath·positionKey·startOffset·endOffset·
     * startLine·endLine·body·textSha256과 선택 embedding(base64)을 가진 배열이다. 시도 횟수는 0으로 돌린다.
     * 먼저 노트 행을 for key share로 잠가 같은 노트의 삭제(문단·색인으로 이어지는 cascade)와 엇갈려 교착이 나지 않게 하고,
     * 노트가 이미 지워졌으면 아무것도 하지 않는다.
     */
    /**
     * 노트의 문단을 바꿔 쓴다. 나눈 본문(bodySha256)이 노트의 지금 본문과 다르면(그 사이 고쳐졌으면) 옛 본문으로 색인을 덮지 않고 false다.
     * 확인부터 쓰기까지 노트 행을 공유 잠금으로 잡아 그 사이 본문이 바뀌지 않게 한다.
     */
    public boolean replace(UUID user,UUID note,int version,String bodySha256,String segment,String embedding,JsonNode rows) {
        var key=Map.of("user",user,"note",note);
        JsonNode current=db.one("select to_jsonb(encode(sha256(convert_to(n.body,'UTF8')),'hex'))::text from note n where n.user_id=:user and n.id=:note for share",key);
        if(current==null || !current.asString().equals(bodySha256)) return false;
        db.write("delete from note_paragraph where user_id=:user and note_id=:note",key);
        db.write("""
          insert into note_paragraph(id,user_id,note_id,ordinal,heading_path,position_key,start_offset,end_offset,start_line,end_line,body,text_sha256,embedding)
          select r.id,:user,:note,r.ordinal,r."headingPath",r."positionKey",r."startOffset",r."endOffset",r."startLine",r."endLine",r.body,r."textSha256",decode(r.embedding,'base64')
          from jsonb_to_recordset(cast(:rows as jsonb)) as r(id uuid,ordinal integer,"headingPath" jsonb,"positionKey" text,"startOffset" integer,"endOffset" integer,
           "startLine" integer,"endLine" integer,body text,"textSha256" text,embedding text)
          """,Map.of("user",user,"note",note,"rows",db.json(rows)));
        var p=new LinkedHashMap<String,Object>(key);p.put("version",version);p.put("hash",bodySha256);p.put("segment",segment);p.put("embedding",embedding);
        db.write("""
          insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status,attempts,indexed_at)
          values(:note,:user,:version,:hash,:segment,:embedding,'pending',0,clock_timestamp())
          on conflict(note_id) do update set note_version=excluded.note_version,body_sha256=excluded.body_sha256,segment_profile=excluded.segment_profile,
           embedding_profile=excluded.embedding_profile,status='pending',attempts=0,indexed_at=excluded.indexed_at
          where note_paragraph_index.user_id=excluded.user_id
          """,p);
        settle(user,note);
        return true;
    }
    /** 임베딩이 없는 문단(문서 순서). */
    public List<JsonNode> unembedded(UUID user,UUID note) {
        return db.rows("""
          select jsonb_build_object('id',p.id,'headingPath',p.heading_path,'text',p.body,'textSha256',p.text_sha256)::text
          from note_paragraph p where p.user_id=:user and p.note_id=:note and p.embedding is null order by p.ordinal
          """,Map.of("user",user,"note",note));
    }
    /** rows는 id·embedding(base64) 배열이다. */
    /** 문단 임베딩을 저장하고 바꾼 문단 수를 준다. 그 사이 노트를 다시 나눠 문단 id가 바뀌었으면 rows보다 적다. */
    public int embed(UUID user,UUID note,JsonNode rows) {
        int stored=db.write("""
          update note_paragraph p set embedding=decode(r.embedding,'base64')
          from jsonb_to_recordset(cast(:rows as jsonb)) as r(id uuid,embedding text) where p.id=r.id and p.user_id=:user and p.note_id=:note
          """,Map.of("user",user,"note",note,"rows",db.json(rows)));
        db.write("update note_paragraph_index set attempts=0 where user_id=:user and note_id=:note",Map.of("user",user,"note",note));
        settle(user,note);
        return stored;
    }
    /** 임베딩이 모두 있으면 ready, 하나라도 없으면 pending이다. */
    public void settle(UUID user,UUID note) {
        db.write("""
          update note_paragraph_index i set status=case when exists(select 1 from note_paragraph p where p.user_id=i.user_id and p.note_id=i.note_id and p.embedding is null)
           then 'pending' else 'ready' end,indexed_at=clock_timestamp() where i.user_id=:user and i.note_id=:note and i.status<>'failed'
          """,Map.of("user",user,"note",note));
    }
    /** 본문은 그대로이고 버전만 바뀐 노트(제목 수정 등). */
    public void version(UUID user,UUID note,int version) {
        db.write("update note_paragraph_index set note_version=:version where user_id=:user and note_id=:note",Map.of("user",user,"note",note,"version",version));
    }
    /** 분할 실패. 그 본문의 분할이 없다는 표시(failed)를 남기고 같은 본문의 연속 실패를 센다. */
    public void segmentFailed(UUID user,UUID note,int version,String bodySha256,String segment,String embedding) {
        var p=new LinkedHashMap<String,Object>();p.put("user",user);p.put("note",note);p.put("version",version);p.put("hash",bodySha256);p.put("segment",segment);p.put("embedding",embedding);
        db.write("""
          insert into note_paragraph_index(note_id,user_id,note_version,body_sha256,segment_profile,embedding_profile,status,attempts,indexed_at)
          values(:note,:user,:version,:hash,:segment,:embedding,'failed',1,clock_timestamp())
          on conflict(note_id) do update set attempts=case when note_paragraph_index.status='failed' and note_paragraph_index.body_sha256=excluded.body_sha256
            and note_paragraph_index.segment_profile=excluded.segment_profile then note_paragraph_index.attempts+1 else 1 end,
           note_version=excluded.note_version,body_sha256=excluded.body_sha256,segment_profile=excluded.segment_profile,embedding_profile=excluded.embedding_profile,
           status='failed',indexed_at=excluded.indexed_at
          where note_paragraph_index.user_id=excluded.user_id
          """,p);
    }
    /** 임베딩 실패. 분할은 그대로 두고 연속 실패를 센다. */
    public void embeddingFailed(UUID user,UUID note) {
        db.write("update note_paragraph_index set attempts=attempts+1,indexed_at=clock_timestamp() where user_id=:user and note_id=:note",Map.of("user",user,"note",note));
    }
    /** 문단 하나의 정보(id·노트·순번·제목 경로·글·글 해시·위치 키·구간)와, 읽었으면 임베딩. */
    public record Paragraph(JsonNode fields,float[] vector) { }
    /** 견줄 후보 노트 하나. rootId는 최상위 주제(미분류면 null), paragraphs는 임베딩이 있는 문단 수다. */
    public record CandidateNote(UUID noteId,UUID rootId,String topicName,String bodySha256,int paragraphs) { }
    /** 후보 문단 하나의 임베딩. 순번은 노트 안 순서다. */
    public record Vector(UUID noteId,int ordinal,float[] vector) { }
    /** 노트와 순번으로 가리킨 문단. */
    public record Position(UUID noteId,int ordinal) { }

    /** 분석한 노트의 문단(임베딩이 있는 것, 문서 순서) 앞의 limit개와 그 임베딩. */
    public List<Paragraph> paragraphs(UUID user,UUID note,int limit) {
        return db.tuples("select jsonb_build_object("+FIELDS+")::text,p.embedding from note_paragraph p"
                +" where p.user_id=:user and p.note_id=:note and p.embedding is not null order by p.ordinal limit :limit",Map.of("user",user,"note",note,"limit",limit))
                .stream().map(row->new Paragraph(db.tree(row[0]),vector((byte[])row[1]))).toList();
    }
    /** 분석한 노트의 문단 앞의 limit개(임베딩이 있든 없든, 문서 순서)의 정보. 임베딩은 읽지 않는다. */
    public List<JsonNode> outline(UUID user,UUID note,int limit) {
        return db.rows("select jsonb_build_object("+FIELDS+")::text from note_paragraph p where p.user_id=:user and p.note_id=:note order by p.ordinal limit :limit",
                Map.of("user",user,"note",note,"limit",limit));
    }
    /**
     * 견줄 후보 노트: 같은 사용자의 다른 노트 가운데 최상위 주제가 다른 노트(노트 id 순). 색인이 지금 본문·profile과 맞고 임베딩이 다 된 노트만 쓴다.
     * root가 null(미분류 노트)이면 주제가 있는 노트만, 아니면 최상위 주제가 다르거나 미분류인 노트다. 미분류끼리는 견주지 않는다.
     */
    public List<CandidateNote> candidateNotes(UUID user,UUID note,UUID root,String segment,String embedding) {
        var p=new LinkedHashMap<String,Object>();p.put("user",user);p.put("note",note);p.put("segment",segment);p.put("embedding",embedding);
        List<JsonNode> rows;
        if(root==null) rows=db.rows(CANDIDATE_NOTES.formatted("r.root_id is not null"),p);
        else { p.put("root",root);rows=db.rows(CANDIDATE_NOTES.formatted("(r.root_id is null or r.root_id<>:root)"),p); }
        return rows.stream().map(row->new CandidateNote(UUID.fromString(row.path("noteId").asString()),
                row.path("rootId").isString()?UUID.fromString(row.path("rootId").asString()):null,row.path("topicName").asString(),
                row.path("bodySha256").asString(),row.path("paragraphs").asInt())).toList();
    }
    /** 노트들의 임베딩이 있는 문단과 임베딩(노트 id, 순번 순). 본문은 읽지 않는다. */
    public List<Vector> vectors(UUID user,Collection<UUID> notes) {
        return db.tuples("""
          select p.note_id,p.ordinal,p.embedding from note_paragraph p where p.user_id=:user and p.note_id in (:notes) and p.embedding is not null
          order by p.note_id,p.ordinal
          """,Map.of("user",user,"notes",notes)).stream().map(row->new Vector((UUID)row[0],((Number)row[1]).intValue(),vector((byte[])row[2]))).toList();
    }
    /** (노트, 순번)으로 가리킨 문단들의 정보. 임베딩은 읽지 않는다. 없는 문단은 빠진다. */
    public List<JsonNode> details(UUID user,Collection<Position> keys) {
        if(keys.isEmpty()) return List.of();
        var rows=tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        for(var key:keys) rows.addObject().put("note",key.noteId().toString()).put("ordinal",key.ordinal());
        return db.rows("select jsonb_build_object("+FIELDS+")::text from note_paragraph p"
                +" join jsonb_to_recordset(cast(:keys as jsonb)) as k(note uuid,ordinal integer) on p.note_id=k.note and p.ordinal=k.ordinal"
                +" where p.user_id=:user",Map.of("user",user,"keys",db.json(rows)));
    }
    /**
     * 한가할 때 색인할 노트 count개(사용자마다 최근에 고친 것부터 돌아가며). 색인이 없거나, 버전·profile이 다르거나, 덜 끝났는데 연속 실패가 attempts번 미만인 노트다.
     * users가 null이면 모든 사용자, 아니면 그 사용자들만이다.
     */
    public List<JsonNode> next(Collection<UUID> users,String segment,String embedding,int attempts,int count) {
        var p=new LinkedHashMap<String,Object>();p.put("segment",segment);p.put("embedding",embedding);p.put("attempts",attempts);p.put("count",count);
        if(users==null) return db.rows(NEXT.formatted(""),p);
        p.put("users",users);
        return db.rows(NEXT.formatted("n.user_id in (:users) and"),p);
    }
    /** 임베딩 bytea(float32 little-endian)를 그대로 벡터로. */
    static float[] vector(byte[] bytes) {
        var buffer=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);float[] out=new float[bytes.length/4];
        for(int i=0;i<out.length;i++) out[i]=buffer.getFloat();
        return out;
    }
    /** 이메일이 목록에 있는 계정(정규화한 이메일). */
    public List<UUID> users(Collection<String> emails) {
        return db.rows("select to_jsonb(id)::text from app_user where lower(btrim(email)) in (:emails) order by id",Map.of("emails",emails))
                .stream().map(n->UUID.fromString(n.asString())).toList();
    }
}
