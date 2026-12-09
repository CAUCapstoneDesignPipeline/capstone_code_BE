package com.example.capstone.analysis.repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

/**
 * 연결형 카드의 문장 색인(note_link_sentence_index·note_link_sentence, docs #92). 노트마다 개념 문장과 그 text의 임베딩을 둔다.
 * 색인은 노트의 지금 본문에 묶이고, 모든 조회·쓰기는 그 사용자의 행만 본다(후보 찾기가 다른 사용자의 문장을 읽지 않는다).
 */
@Repository
public class LinkSentenceRepository {
    private final AnalysisStore db;
    public LinkSentenceRepository(AnalysisStore db) { this.db=db; }

    public JsonNode index(UUID user,UUID note) {
        return db.one("select to_jsonb(i)::text from note_link_sentence_index i where i.user_id=:user and i.note_id=:note",Map.of("user",user,"note",note));
    }
    /** 글(text_sha256)이 같은 예전 문장의 임베딩 base64. 같은 임베딩 profile로 만든 것만 준다. */
    public Map<String,String> embeddings(UUID user,UUID note,String embedding) {
        var out=new LinkedHashMap<String,String>();
        for(JsonNode row:db.rows("""
          select jsonb_build_object('hash',s.text_sha256,'embedding',encode(s.embedding,'base64'))::text
          from note_link_sentence s join note_link_sentence_index i on i.note_id=s.note_id and i.user_id=s.user_id
          where s.user_id=:user and s.note_id=:note and s.embedding is not null and i.embedding_profile=:embedding order by s.ordinal
          """,Map.of("user",user,"note",note,"embedding",embedding))) out.putIfAbsent(row.path("hash").asString(),row.path("embedding").asString().replace("\n",""));
        return out;
    }
    /**
     * 노트의 문장을 새 결과로 바꾸고 색인 상태를 그 본문으로 맞춘다. rows는 id·ordinal·keyword·aliases·text·startOffset·endOffset·quote·terms·textSha256과
     * 선택 embedding(base64)을 가진 배열이다. 노트 행을 for key share로 잠가 같은 노트의 삭제와 엇갈리지 않게 하고, 그 사이 본문이 바뀌었거나 노트가 지워졌으면
     * 옛 본문으로 덮지 않고 false다.
     */
    public boolean replace(UUID user,UUID note,int version,String bodySha256,String sentence,String embedding,JsonNode rows) {
        var key=Map.of("user",user,"note",note);
        JsonNode current=db.one("select to_jsonb(encode(sha256(convert_to(n.body,'UTF8')),'hex'))::text from note n where n.user_id=:user and n.id=:note for key share",key);
        if(current==null || !current.asString().equals(bodySha256)) return false;
        db.write("delete from note_link_sentence where user_id=:user and note_id=:note",key);
        db.write("""
          insert into note_link_sentence(id,user_id,note_id,ordinal,keyword,aliases,text,start_offset,end_offset,quote,terms,text_sha256,embedding)
          select r.id,:user,:note,r.ordinal,r.keyword,r.aliases,r.text,r."startOffset",r."endOffset",r.quote,r.terms,r."textSha256",decode(r.embedding,'base64')
          from jsonb_to_recordset(cast(:rows as jsonb)) as r(id uuid,ordinal integer,keyword text,aliases jsonb,text text,"startOffset" integer,"endOffset" integer,
           quote text,terms jsonb,"textSha256" text,embedding text)
          """,Map.of("user",user,"note",note,"rows",db.json(rows)));
        var p=new LinkedHashMap<String,Object>(key);p.put("version",version);p.put("hash",bodySha256);p.put("sentence",sentence);p.put("embedding",embedding);
        db.write("""
          insert into note_link_sentence_index(note_id,user_id,note_version,body_sha256,sentence_profile,embedding_profile,status,attempts,indexed_at)
          values(:note,:user,:version,:hash,:sentence,:embedding,'pending',0,clock_timestamp())
          on conflict(note_id) do update set note_version=excluded.note_version,body_sha256=excluded.body_sha256,sentence_profile=excluded.sentence_profile,
           embedding_profile=excluded.embedding_profile,status='pending',attempts=0,indexed_at=excluded.indexed_at
          where note_link_sentence_index.user_id=excluded.user_id
          """,p);
        settle(user,note);
        return true;
    }
    /** 임베딩이 없는 문장(id·text). */
    public List<JsonNode> unembedded(UUID user,UUID note) {
        return db.rows("select jsonb_build_object('id',s.id,'text',s.text)::text from note_link_sentence s where s.user_id=:user and s.note_id=:note and s.embedding is null order by s.ordinal",
                Map.of("user",user,"note",note));
    }
    /** 문장 임베딩을 저장하고 모두 차면 색인 상태를 ready로 둔다. */
    public int embed(UUID user,UUID note,JsonNode rows) {
        int stored=db.write("""
          update note_link_sentence s set embedding=decode(r.embedding,'base64')
          from jsonb_to_recordset(cast(:rows as jsonb)) as r(id uuid,embedding text) where s.id=r.id and s.user_id=:user and s.note_id=:note
          """,Map.of("user",user,"note",note,"rows",db.json(rows)));
        settle(user,note);
        return stored;
    }
    /** 임베딩이 모두 있으면 ready, 하나라도 없으면 pending이다. 실패 수는 0으로 돌린다. */
    public void settle(UUID user,UUID note) {
        db.write("""
          update note_link_sentence_index i set status=case when exists(select 1 from note_link_sentence s where s.user_id=i.user_id and s.note_id=i.note_id and s.embedding is null)
           then 'pending' else 'ready' end,attempts=0,indexed_at=clock_timestamp() where i.user_id=:user and i.note_id=:note
          """,Map.of("user",user,"note",note));
    }
    /** 색인 실패. 같은 본문·profile의 연속 실패를 센다. */
    public void failed(UUID user,UUID note,int version,String bodySha256,String sentence,String embedding) {
        var p=new LinkedHashMap<String,Object>();p.put("user",user);p.put("note",note);p.put("version",version);p.put("hash",bodySha256);p.put("sentence",sentence);p.put("embedding",embedding);
        db.write("""
          insert into note_link_sentence_index(note_id,user_id,note_version,body_sha256,sentence_profile,embedding_profile,status,attempts,indexed_at)
          select :note,:user,:version,:hash,:sentence,:embedding,'failed',1,clock_timestamp() where exists(select 1 from note n where n.user_id=:user and n.id=:note)
          on conflict(note_id) do update set attempts=case when note_link_sentence_index.body_sha256=excluded.body_sha256
            and note_link_sentence_index.sentence_profile=excluded.sentence_profile then note_link_sentence_index.attempts+1 else 1 end,
           note_version=excluded.note_version,body_sha256=excluded.body_sha256,sentence_profile=excluded.sentence_profile,embedding_profile=excluded.embedding_profile,
           status='failed',indexed_at=excluded.indexed_at
          where note_link_sentence_index.user_id=excluded.user_id
          """,p);
    }
    /**
     * 후보 찾기에 쓰는 이 사용자의 문장 전부. 색인이 다 됐고(ready) 지금 본문·profile과 맞는 노트의 것만 준다(색인이 지금 본문과 맞지 않는 노트는 후보에서 뺀다).
     * 줄마다 id·noteId·noteVersion·noteTitle·ordinal·keyword·aliases·text·startOffset·endOffset·quote·terms와 embedding(base64)이다.
     */
    public List<JsonNode> sentences(UUID user,String sentence,String embedding) {
        return db.rows("""
          select jsonb_build_object('id',s.id,'noteId',s.note_id,'noteVersion',n.version,'noteTitle',n.title,'ordinal',s.ordinal,'keyword',s.keyword,'aliases',s.aliases,
            'text',s.text,'startOffset',s.start_offset,'endOffset',s.end_offset,'quote',s.quote,'terms',s.terms,'embedding',encode(s.embedding,'base64'))::text
          from note_link_sentence s join note_link_sentence_index i on i.note_id=s.note_id and i.user_id=s.user_id
           join note n on n.id=s.note_id and n.user_id=s.user_id
          where s.user_id=:user and i.status='ready' and i.sentence_profile=:sentence and i.embedding_profile=:embedding
           and i.body_sha256=encode(sha256(convert_to(n.body,'UTF8')),'hex') and s.embedding is not null
          order by s.note_id,s.ordinal
          """,Map.of("user",user,"sentence",sentence,"embedding",embedding));
    }
}
