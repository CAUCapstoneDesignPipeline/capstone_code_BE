package com.example.capstone.analysis.repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 비슷한 개념 추천의 단계 결과 보관(analogy_memo). 내용이 같은 입력이면 AI를 다시 부르지 않는다. 작업과 무관하게 남고,
 * 키는 사용자·단계·입력 해시다. vectors는 가상 대응 글의 임베딩(float32 1,024개씩, base64로 오간다)이다.
 * summary 단계는 AI 결과의 보관이 아니라 가상 대응이 낸 문단의 구조 요약을 문단 단위로 모아 둔 것이고, 고르기의 후보 글로 쓴다(docs #90).
 * 오래 쓰지 않은 행은 한가할 때 채우기가 조금씩 지운다({@link #tidy}).
 */
@Repository
public class AnalogyMemoRepository {
    private final AnalysisStore db;
    public AnalogyMemoRepository(AnalysisStore db) { this.db=db; }

    /** 보관한 값(value, vectors). 없으면 null이다. 읽으면 used_at을 새로 한다. */
    public JsonNode find(UUID user,String stage,String input) {
        return db.one("""
          update analogy_memo set used_at=clock_timestamp() where user_id=:user and stage=:stage and input_sha256=:input
          returning jsonb_build_object('value',value,'vectors',encode(vectors,'base64'))::text
          """,Map.of("user",user,"stage",stage,"input",input));
    }
    /**
     * used_at이 retentionSeconds초보다 오래된 행을 오래된 것부터 count개까지 지운다(analogy_memo_used 색인). 지운 수를 준다.
     * 한 번에 지우는 수를 묶어 한가할 때 조금씩 정리한다.
     */
    public int tidy(long retentionSeconds,int count) {
        return db.write("""
          delete from analogy_memo m using(select o.user_id,o.stage,o.input_sha256 from analogy_memo o
            where o.used_at<clock_timestamp()-make_interval(secs=>cast(:seconds as double precision)) order by o.used_at limit :count) old
          where m.user_id=old.user_id and m.stage=old.stage and m.input_sha256=old.input_sha256
          """,Map.of("seconds",retentionSeconds,"count",count));
    }
    /** other는 mapping의 상대 노트(그 밖에는 null), vectors는 base64(없으면 null)다. */
    public void save(UUID user,UUID note,UUID other,String stage,String input,JsonNode value,String vectors) {
        ObjectNode row=tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();row.set("value",value);
        if(other!=null) row.put("other",other.toString());
        if(vectors!=null) row.put("vectors",vectors);
        db.write("""
          insert into analogy_memo(user_id,note_id,other_note_id,stage,input_sha256,value,vectors,used_at)
          select :user,:note,cast(r->>'other' as uuid),:stage,:input,r->'value',decode(r->>'vectors','base64'),clock_timestamp() from (select cast(:row as jsonb) r) x
          on conflict(user_id,stage,input_sha256) do update set note_id=excluded.note_id,other_note_id=excluded.other_note_id,value=excluded.value,
           vectors=excluded.vectors,used_at=excluded.used_at
          """,Map.of("user",user,"note",note,"stage",stage,"input",input,"row",db.json(row)));
    }
    /** 문단의 구조 요약 하나: 그 문단의 노트, 입력 키(노트 id와 문단 글 해시로 만든다), 요약 글. */
    public record Summary(UUID note,String input,String text) { }
    /**
     * 문단의 구조 요약(stage summary)을 한 문장으로 보관한다. 같은 키는 덮어쓰고(한 묶음 안에서 겹치면 뒤의 것), 값은 {"summary": 글}이며
     * other_note_id·vectors는 null이다(docs #90).
     */
    public void saveSummaries(UUID user,Collection<Summary> summaries) {
        // 동시에 도는 묶음끼리 같은 행들을 다른 순서로 잠그지 않도록 키 순으로 넣는다.
        var unique=new TreeMap<String,Summary>();for(Summary summary:summaries) unique.put(summary.input(),summary);
        if(unique.isEmpty()) return;
        var rows=JsonNodeFactory.instance.arrayNode();
        for(Summary summary:unique.values()) rows.addObject().put("note",summary.note().toString()).put("input",summary.input()).put("summary",summary.text());
        db.write("""
          insert into analogy_memo(user_id,note_id,other_note_id,stage,input_sha256,value,vectors,used_at)
          select :user,r.note,null,'summary',r.input,jsonb_build_object('summary',r.summary),null,clock_timestamp()
          from jsonb_to_recordset(cast(:rows as jsonb)) as r(note uuid,input text,summary text)
          on conflict(user_id,stage,input_sha256) do update set note_id=excluded.note_id,other_note_id=null,value=excluded.value,vectors=null,used_at=excluded.used_at
          """,Map.of("user",user,"rows",db.json(rows)));
    }
    /** 입력 키마다 보관한 구조 요약 글(없는 키는 빠진다). 한 문장으로 읽고 읽은 행의 used_at을 새로 한다. */
    public Map<String,String> summaries(UUID user,Collection<String> inputs) {
        if(inputs.isEmpty()) return Map.of();
        var out=new HashMap<String,String>();
        for(JsonNode row:db.rows("""
          update analogy_memo set used_at=clock_timestamp() where user_id=:user and stage='summary' and input_sha256 in (:inputs)
          returning jsonb_build_object('input',input_sha256,'summary',value->>'summary')::text
          """,Map.of("user",user,"inputs",Set.copyOf(inputs)))) if(row.path("summary").isString()) out.put(row.path("input").asString(),row.path("summary").asString());
        return out;
    }
}
