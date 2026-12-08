package com.example.capstone.analysis.support;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AnalogyText;

/**
 * 비슷한 개념 추천 다섯 요청의 합성 대역. 실제 분할·LLM을 모사하지 않고 계약의 모양만 지킨다.
 * 임베딩은 MARKERS의 단어가 글에 있는지로 만든 벡터라, 같은 표지 단어를 쓴 문단끼리 가깝다.
 * failures에 경로별로 실패를 넣는다: 503, 503:초(Retry-After), 422, profile422(UNSUPPORTED_PROFILE), garbage(JSON 아님), schema(필드 누락), invalid(검증 실패),
 * meta(provider 불일치), sleep:밀리초. 키를 "경로#n"으로 넣으면 그 경로의 n번째 호출에만 쓴다.
 */
public final class SyntheticAnalogy {
    public static final List<String> PROFILES=List.of("analogy-segment-1","analogy-hypotheses-llm-1","analogy-rank-llm-1","analogy-map-llm-1","analogy-verify-llm-1");
    public static final List<String> MARKERS=List.of("독점","상한","선점","경쟁","기록","복구","교체","잠금","분할","병합","압축","지연");
    private static final Pattern HEADING=Pattern.compile("^ {0,3}(#{1,6})[ \\t]+(.*?)[ \\t#]*$");
    private final ObjectMapper mapper=new ObjectMapper();
    public final Map<String,String> failures=new ConcurrentHashMap<>();
    /** 대응 작성의 상태(card·none)와 검사 결과(pass·idea-fail·item-fail). */
    public volatile String mapping="card",verdict="pass";
    /** 가상 대응이 모든 문단을 failed로 답하게 한다. */
    public volatile boolean hypothesesFailed;
    /** 가상 대응 글을 길게 만든다(요약 600자, 첫 다른 주제의 대응 개념 글 1,000자). 임베딩 묶음이 가상 대응마다 따로 나뉜다. */
    public volatile boolean longHypotheses;
    /** 고르기가 한 요청 안의 i번째 질의마다 후보 순서를 i칸 돌려 답한다(글이 같은 질의들이 서로 다른 후보를 1위로 갖게 한다). */
    public volatile boolean rotateRankings;
    /** 경로에 처음 들어올 때 부르는 훅(그 경로의 n번째 호출 전에). 값은 경로와 호출 순번이다. */
    public volatile java.util.function.BiConsumer<String,Integer> onCall;
    /** 요청 내용으로 실패·지연을 정한다(failures와 같은 값을 돌려주고, null이면 failures를 본다). 경로와 요청을 받는다. */
    public volatile java.util.function.BiFunction<String,JsonNode,String> failureFor;
    /** 대응 작성의 상태(card·none)·검사 결과(pass·idea-fail·item-fail)를 요청 내용으로 정한다(null이면 mapping·verdict). */
    public volatile java.util.function.Function<JsonNode,String> mappingFor,verdictFor;
    /** 경로마다 동시에 처리 중인 요청 수의 최댓값(reset 뒤). 임베딩 요청이 겹쳤는지 본다. */
    public final Map<String,Integer> peak=new ConcurrentHashMap<>();
    /** 모든 경로를 합쳐 동시에 처리 중인 요청 수의 최댓값(reset·clearPeaks 뒤). 추천의 AI 동시 호출 수를 본다. */
    public volatile int peakAll;
    private final Map<String,Integer> active=new java.util.HashMap<>();
    private final Map<String,Integer> counts=new ConcurrentHashMap<>();
    public volatile String blockPath;
    public volatile CountDownLatch entered=new CountDownLatch(0),release=new CountDownLatch(0);

    public void reset() { failures.clear();mapping="card";verdict="pass";hypothesesFailed=false;longHypotheses=false;rotateRankings=false;onCall=null;failureFor=null;mappingFor=null;verdictFor=null;counts.clear();clearPeaks();blockPath=null;entered=new CountDownLatch(0);release=new CountDownLatch(0); }
    /** 최댓값만 지운다(지금 처리 중인 수는 그대로 센다). */
    public void clearPeaks() { synchronized(active) { peak.clear();peakAll=active.values().stream().mapToInt(Integer::intValue).sum(); } }

    /** 요청 처리를 시작·끝낸다(끝은 응답을 다 쓴 뒤). */
    public void begin(String path) {
        synchronized(active) { peak.merge(path,active.merge(path,1,Integer::sum),Math::max);peakAll=Math.max(peakAll,active.values().stream().mapToInt(Integer::intValue).sum()); }
    }
    public void end(String path) { synchronized(active) { active.merge(path,-1,Integer::sum); } }

    public static boolean handles(String path) { return path.startsWith("/analogy/") || path.equals("/verifications/analogies"); }

    /** 응답 상태와 본문(null이면 본문 없음)과 Retry-After(null이면 없음). */
    public record Reply(int status,String body,String retryAfter) {
        Reply(int status,String body) { this(status,body,null); }
    }
    /** 그 경로가 지금까지 불린 횟수(reset 뒤). */
    public int count(String path) { return counts.getOrDefault(path,0); }

    /** 실패를 넣었으면 그 응답을, 아니면 null을 준다. 정상 응답은 SyntheticPipelineServer가 respond로 만든다. */
    public Reply intercept(String path,JsonNode request,Consumer<ObjectNode> normal) throws Exception {
        // 기존 그래프 흐름의 개념 임베딩(합성 추출의 한 글자 이름)은 건드리지 않는다.
        if(path.equals("/embeddings") && request.path("items").valueStream().allMatch(item->item.path("text").asString().length()<=1)) return null;
        int count=counts.merge(path,1,Integer::sum);
        var hook=onCall;if(hook!=null) hook.accept(path,count);
        if(path.equals(blockPath)) { entered.countDown();release.await(30,TimeUnit.SECONDS); }
        var by=failureFor;String failure=by==null?null:by.apply(path,request);
        if(failure==null) failure=failures.getOrDefault(path+"#"+count,failures.get(path));
        if(failure==null) return null;
        if(failure.startsWith("sleep:")) { Thread.sleep(Long.parseLong(failure.substring(6)));return null; }
        return switch(failure) {
            case "503" -> new Reply(503,"{\"error\":{\"code\":\"SERVICE_UNAVAILABLE\",\"message\":\"x\",\"retryable\":true,\"requestId\":\"x\"}}");
            case String retry when retry.startsWith("503:") -> new Reply(503,"{\"error\":{\"code\":\"SERVICE_UNAVAILABLE\",\"message\":\"x\",\"retryable\":true,\"requestId\":\"x\"}}",retry.substring(4));
            case "422" -> new Reply(422,"{\"error\":{\"code\":\"INVALID_SPAN\",\"message\":\"x\",\"retryable\":false,\"requestId\":\"x\"}}");
            case "profile422" -> new Reply(422,"{\"error\":{\"code\":\"UNSUPPORTED_PROFILE\",\"message\":\"x\",\"retryable\":false,\"requestId\":\"x\"}}");
            case "garbage" -> new Reply(200,"{not json");
            default -> {
                ObjectNode body=mapper.createObjectNode();normal.accept(body);
                switch(failure) {
                    case "schema" -> { body.remove("meta"); }
                    case "invalid" -> { ObjectNode context=(ObjectNode)body.path("context").deepCopy();context.put("noteVersion",context.path("noteVersion").asInt()+1);body.set("context",context); }
                    case "meta" -> ((ObjectNode)body.path("meta")).put("provider","unknown-provider");
                    default -> throw new IllegalArgumentException(failure);
                }
                yield new Reply(200,mapper.writeValueAsString(body));
            }
        };
    }

    /** 표지 단어로 만든 1,024차원 벡터. 표지가 없어도 길이가 0이 되지 않게 마지막 칸을 둔다. */
    public static ArrayNode vector(ObjectMapper mapper,String text) {
        ArrayNode v=mapper.createArrayNode();
        for(int i=0;i<1024;i++) v.add(i<MARKERS.size() && text.contains(MARKERS.get(i))?1.0:i==1023?0.1:0.0);
        return v;
    }

    public void respond(String path,JsonNode q,ObjectNode r) {
        switch(path) {
            case "/analogy/paragraphs" -> segment(q,r);
            case "/analogy/hypotheses" -> {
                ArrayNode out=r.putArray("hypotheses");
                for(var p:q.path("paragraphs")) {
                    ObjectNode h=out.addObject().put("paragraphId",p.path("paragraphId").asString());
                    if(hypothesesFailed) { h.put("status","failed").put("summary","");h.putArray("analogs");continue; }
                    String summary=String.join(" ",markers(p.path("text").asString()));
                    if(!longHypotheses || q.path("otherTopics").isEmpty()) { h.put("status","generated").put("summary",summary);h.putArray("analogs");continue; }
                    h.put("status","generated").put("summary",pad(summary,600));
                    h.putArray("analogs").addObject().put("topic",q.path("otherTopics").get(0).asString()).put("text",pad(summary+" 대응",1000));
                }
                r.putObject("usage").put("inputTokens",100).put("outputTokens",20);
            }
            case "/analogy/rankings" -> {
                ArrayNode out=r.putArray("rankings");int at=0;
                for(var query:q.path("queries")) {
                    List<String> own=markers(query.path("text").asString());var candidates=new ArrayList<JsonNode>();query.path("candidates").forEach(candidates::add);
                    candidates.sort(Comparator.comparingLong((JsonNode c)->-markers(c.path("text").asString()).stream().filter(own::contains).count()).thenComparing(c->c.path("candidateId").asString()));
                    if(rotateRankings) java.util.Collections.rotate(candidates,-at);at++;
                    ArrayNode ranked=out.addObject().put("paragraphId",query.path("paragraphId").asString()).put("status","ranked").putArray("ranked");
                    candidates.stream().limit(10).forEach(c->ranked.add(c.path("candidateId").asString()));
                }
                r.putObject("usage").put("inputTokens",300).put("outputTokens",10);
            }
            case "/analogy/mappings" -> {
                var items=items(q);var by=mappingFor;String state=by==null?mapping:by.apply(q);
                if(!"card".equals(state) || items.size()<2) { r.put("status","none").putNull("card");r.put("noneReason",items.size()<2?"too_few_items":"declined").put("droppedItems",0); }
                else {
                    ObjectNode card=r.put("status","card").putObject("card").put("idea","먼저 잡은 쪽이 계속 쓰지 못하게 한 번에 쓰는 양을 묶는다.");
                    card.set("items",items);card.put("difference","한쪽은 다음 차례를 정해 두고 다른 쪽은 다시 경쟁한다.");
                    r.putNull("noneReason").put("droppedItems",0);
                }
                r.putObject("usage").put("inputTokens",500).put("outputTokens",80);
            }
            case "/verifications/analogies" -> {
                var outcomes=new ArrayList<String>();var by=verdictFor;String kind=by==null?verdict:by.apply(q);
                ArrayNode verdicts=r.putArray("itemVerdicts");int index=0;
                for(var item:q.path("card").path("items")) {
                    String outcome="item-fail".equals(kind) && index++==0?"fail":"pass";outcomes.add(outcome);
                    verdicts.addObject().put("itemRef",item.path("itemRef").asString()).put("outcome",outcome).put("reason","합성 판정");
                }
                String idea="idea-fail".equals(kind)?"fail":"pass";outcomes.add(idea);outcomes.add("pass");
                r.putObject("ideaVerdict").put("outcome",idea).put("reason","합성 판정");
                r.putObject("differenceVerdict").put("outcome","pass").put("reason","합성 판정");
                r.put("overall",outcomes.stream().allMatch("pass"::equals)?"pass":outcomes.contains("fail")?"fail":"uncertain");
                r.putObject("usage").put("inputTokens",600).put("outputTokens",40);
            }
            default -> throw new IllegalArgumentException(path);
        }
    }

    /** 대응 항목: 두 문단의 제목이 아닌 줄을 차례로 짝지어 셋까지. 근거는 그 줄 전체다. */
    private ArrayNode items(JsonNode q) {
        var a=lines(q,"a");var b=lines(q,"b");ArrayNode items=mapper.createArrayNode();
        for(int i=0;i<Math.min(3,Math.min(a.size(),b.size()));i++) {
            ObjectNode item=items.addObject().put("itemRef","m-"+(i+1)).put("aItem","항목 "+(i+1)).put("bItem","항목 "+(i+1));
            item.set("aEvidence",a.get(i));item.set("bEvidence",b.get(i));
        }
        return items;
    }
    private List<ObjectNode> lines(JsonNode q,String side) {
        JsonNode paragraph=q.path(side);String quote=paragraph.path("quote").asString();int base=paragraph.path("startOffset").asInt();var out=new ArrayList<ObjectNode>();int at=0;
        for(String line:quote.split("\n",-1)) {
            if(!line.isBlank() && !HEADING.matcher(line).matches()) out.add(mapper.createObjectNode().put("noteId",paragraph.path("noteId").asString()).put("noteVersion",paragraph.path("noteVersion").asInt())
                    .put("bodySha256",paragraph.path("bodySha256").asString()).put("startOffset",base+at).put("endOffset",base+at+line.length()).put("quote",line));
            at+=line.length()+1;
        }
        return out;
    }
    private static List<String> markers(String text) { return MARKERS.stream().filter(text::contains).toList(); }
    private static String pad(String text,int length) { return (text+" "+"가".repeat(length)).substring(0,length); }

    /** 제목 단위로 나눈다. 구간은 첫 줄(제목 줄)부터 마지막 비어 있지 않은 줄까지, text는 제목이 아닌 줄이다. 조각으로 나누지 않는다. */
    private void segment(JsonNode q,ObjectNode r) {
        String body=q.path("note").path("body").asString();String[] lines=body.split("\n",-1);int[] starts=new int[lines.length];
        for(int i=0,at=0;i<lines.length;at+=lines[i].length()+1,i++) starts[i]=at;
        var sections=new ArrayList<int[]>();var paths=new ArrayList<List<String>>();var stack=new ArrayList<Object[]>();List<String> path=List.of();int start=0;
        for(int i=0;i<lines.length;i++) {
            var m=HEADING.matcher(lines[i]);if(!m.matches()) continue;
            sections.add(new int[]{start,i-1});paths.add(path);
            int level=m.group(1).length();while(!stack.isEmpty() && (int)stack.getLast()[0]>=level) stack.removeLast();
            stack.add(new Object[]{level,m.group(2).strip()});path=stack.stream().map(s->(String)s[1]).filter(s->!s.isEmpty()).toList();start=i;
        }
        sections.add(new int[]{start,lines.length-1});paths.add(path);
        ArrayNode out=r.putArray("paragraphs");int shortCount=0,empty=0;var seen=new LinkedHashMap<List<String>,Integer>();
        for(int s=0;s<sections.size();s++) {
            int first=sections.get(s)[0],last=sections.get(s)[1];List<String> headings=paths.get(s);
            if(last<first) continue;
            var text=new ArrayList<String>();int lastText=-1;
            for(int i=first;i<=last;i++) if(!HEADING.matcher(lines[i]).matches()) { text.add(lines[i]);if(!lines[i].isBlank()) lastText=i; }
            if(headings.isEmpty() && lastText<0) continue;
            int occurrence=seen.merge(headings,1,Integer::sum)-1;
            if(lastText<0) { empty++;continue; }
            String joined=String.join("\n",text).strip();
            if(AnalogyText.nonspace(joined)<80) { shortCount++;continue; }
            int begin=HEADING.matcher(lines[first]).matches()?first:firstNonBlank(lines,first);
            ObjectNode p=out.addObject().put("ordinal",out.size()-1);p.set("headingPath",mapper.valueToTree(headings));
            p.put("headingOccurrence",occurrence).put("part",0).put("parts",1).put("startOffset",starts[begin]).put("endOffset",starts[lastText]+lines[lastText].length())
                    .put("quote",body.substring(starts[begin],starts[lastText]+lines[lastText].length())).put("startLine",begin+1).put("endLine",lastText+1)
                    .put("text",joined).put("embeddingText",AnalogyText.embeddingText(headings,joined)).put("charCount",AnalogyText.nonspace(joined));
        }
        r.putObject("excluded").put("short",shortCount).put("empty",empty);
    }
    private static int firstNonBlank(String[] lines,int from) { int i=from;while(lines[i].isBlank()) i++;return i; }
}
