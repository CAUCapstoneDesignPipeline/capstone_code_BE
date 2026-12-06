package com.example.capstone.analysis.repository;

import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 비슷한 개념 추천의 단계 결과 보관(analogy_memo). 내용이 같은 입력이면 AI를 다시 부르지 않는다. 작업과 무관하게 남고,
 * 키는 사용자·단계·입력 해시다. vectors는 가상 대응 글의 임베딩(float32 1,024개씩, base64로 오간다)이다.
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
}
