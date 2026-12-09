package com.example.capstone.analysis.support;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import com.example.capstone.analysis.client.AiResponseValidator;
import com.example.capstone.analysis.client.AnalogyText;

/**
 * 순위 요청의 구조 요약(#260) 테스트가 함께 쓰는 도우미. 구현의 키 계산을 부르지 않고 계약의 식을 다시 계산한다.
 */
public final class RankSummarySupport {
    private RankSummarySupport() { }

    /** 표지 단어마다 700자를 넘는 한 문단짜리 절을 둔 본문. 끝에 절마다 다른 꼬리가 있어 앞 700자만 자른 글과 구분된다. */
    public static String longBody(String head,String... markers) {
        var out=new StringBuilder(head);
        for(String marker:markers) {
            var text=new StringBuilder("첫째 줄은 "+marker+"에 관한 시험 설명이다. ");
            while(text.length()<1100) text.append("여러 쪽이 같은 자원을 함께 쓰는 상황을 길게 적어 둔다. ");
            out.append("\n\n## ").append(marker).append(" 절\n\n").append(text).append("꼬리-").append(marker);
        }
        return out.append("\n").toString();
    }

    /** 문단 요약 보관 키: ["summary","노트 id","글 해시"]의 해시. */
    public static String summaryKey(UUID note,String textSha256) {
        return AiResponseValidator.hash("[\"summary\",\""+note+"\",\""+textSha256+"\"]");
    }

    /** 문단 하나의 요약 행을 심는다(이미 있으면 글을 덮어쓴다). */
    public static void seedSummary(JdbcTemplate jdbc,UUID user,UUID paragraph,String summary) {
        var row=jdbc.queryForMap("select note_id,text_sha256 from note_paragraph where id=?",paragraph);
        jdbc.update("""
                insert into analogy_memo(user_id,note_id,other_note_id,stage,input_sha256,value,vectors,used_at)
                values (?,?,null,'summary',?,jsonb_build_object('summary',?::text),null,clock_timestamp())
                on conflict(user_id,stage,input_sha256) do update set value=excluded.value""",
                user,row.get("note_id"),summaryKey((UUID)row.get("note_id"),(String)row.get("text_sha256")),summary);
    }

    public static String paragraphBody(JdbcTemplate jdbc,String paragraphId) {
        return jdbc.queryForObject("select body from note_paragraph where id=?::uuid",String.class,paragraphId);
    }

    /** 고르기 요청(queries가 있는 요청)만. */
    public static List<JsonNode> rankingRequests(List<JsonNode> requests) {
        var out=new ArrayList<JsonNode>();
        for(JsonNode request:List.copyOf(requests)) if(request.has("queries")) out.add(request);
        return out;
    }

    /**
     * 요약을 쓰기 전의 순위 보관 키 식을 요청 본문과 DB 행으로 다시 계산한다:
     * hash(["ranking", 고르기 profile, 질의 제목 경로, 질의 글, 주제 이름, 후보별 [노트 id, 글 해시, 앞 50자 주제 이름, 제목 경로를 \u001f로 이은 글]의 문자열을 정렬한 목록]).
     */
    public static String preSummaryRankingKey(ObjectMapper mapper,JdbcTemplate jdbc,String rankProfile,JsonNode request,JsonNode query) {
        var identity=new ArrayList<String>();
        for(JsonNode candidate:query.path("candidates")) {
            var row=jdbc.queryForMap("select note_id,text_sha256 from note_paragraph where id=?::uuid",candidate.path("candidateId").asString());
            var path=new ArrayList<String>();candidate.path("headingPath").forEach(h->path.add(h.asString()));
            identity.add(List.of(row.get("note_id").toString(),(String)row.get("text_sha256"),AnalogyText.cut(candidate.path("topicName").asString(),50),String.join("\u001f",path)).toString());
        }
        java.util.Collections.sort(identity);
        ArrayNode parts=mapper.createArrayNode();
        parts.add("ranking").add(rankProfile);
        parts.add(mapper.valueToTree(query.path("headingPath")));
        parts.add(query.path("text").asString()).add(request.path("topicName").asString());
        parts.add(mapper.valueToTree(identity));
        return AiResponseValidator.hash(parts.toString());
    }
}
