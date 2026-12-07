package com.example.capstone.conversion.worker;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.analysis.client.AiResponseValidator;

/**
 * 필기 변환의 쪽별 결과를 변환 결과(result) 모양으로 모은다(rules.md "결과"). 외부 호출이나 DB를 쓰지 않는다.
 * <ul>
 *   <li>markdown: 옮긴 쪽의 글을 쪽 순서대로 빈 줄 하나("\n\n")를 사이에 두고 이어 붙인다. 빈 쪽은 넣지 않는다.</li>
 *   <li>50,000자를 넘게 되는 쪽부터는 모두 failed·TEXT_LIMIT이고 그 앞 쪽까지만 넣는다.</li>
 *   <li>pages: 쪽마다 한 줄, route는 handwriting. mappings: 옮긴 쪽마다 쪽 전체([0,0,1,1])와 unverified. unknownRegions: 옮긴 쪽의 것만 page·reason·hint로.</li>
 *   <li>쪽마다의 AI engineRevision과 토큰 수는 결과에 넣지 않는다(공개 응답으로 그대로 나가기 때문).</li>
 * </ul>
 */
public final class HandwritingPages {
    public static final int MAX_MARKDOWN_CHARS=50_000;
    public static final String SEPARATOR="\n\n";
    /** 쪽 하나의 읽지 못한 곳 상한(계약). */
    public static final int MAX_UNKNOWN_PER_PAGE=200;
    /**
     * 결과 전체의 읽지 못한 곳에 쓸 수 있는 UTF-8 바이트(대략). 결과는 4MiB를 넘으면 검사에서 통째로 버려진다.
     * markdown과 mappings의 quote(각 50,000자)를 빼고도 남도록 2MiB로 두고, 넘치는 뒤쪽 항목은 싣지 않는다(markdown 안의 [읽지 못함] 표시는 그대로다).
     */
    static final long MAX_UNKNOWN_BYTES=2L*1024*1024;
    private HandwritingPages() { }

    public record Unknown(String reason,String hint) { }
    /**
     * 쪽 하나의 결과. status는 converted·unreadable·failed. converted와 unreadable은 AI의 답을 받아 검사를 마친 쪽이고 engineRevision이 있다.
     * usageKnown이 false면 이 답에 토큰 수가 없었다.
     */
    public record Page(int page,String status,String errorCode,String markdown,List<Unknown> unknown,String engineRevision,long inputTokens,long outputTokens,boolean usageKnown) {
        public static Page failed(int page,String code) { return new Page(page,"failed",code,null,List.of(),null,0,0,false); }
        public boolean answered() { return engineRevision!=null; }
        @Override public String toString() { return "HandwritingPage[page="+page+", status="+status+", errorCode="+errorCode+"]"; }
    }

    static int length(String text) { return text.codePointCount(0,text.length()); }
    /** 코드 포인트 max개까지 자른다. */
    static String cut(String text,int max) { return length(text)<=max?text:text.substring(0,text.offsetByCodePoints(0,max)); }
    /** JSON에 실었을 때의 바이트 수(넉넉히). 제어 문자는 \\uXXXX 여섯 바이트로 센다. */
    static long utf8(String text) {
        long bytes=0;
        for(int i=0;i<text.length();) { int cp=text.codePointAt(i);i+=Character.charCount(cp);bytes+=cp<0x20 || cp=='"' || cp=='\\'?6:cp<0x80?1:cp<0x800?2:cp<0x10000?3:4; }
        return bytes;
    }

    /** 앞에서부터 끊김 없이 끝난 쪽들로 이어 붙인 글이 한도를 넘었는가. 넘었으면 남은 쪽을 보내지 않는다. */
    public static boolean overflowed(Page[] pages) {
        int used=0;boolean any=false;
        for(int i=1;i<pages.length && pages[i]!=null;i++) {
            if(!"converted".equals(pages[i].status()))continue;
            used+=length(pages[i].markdown())+(any?SEPARATOR.length():0);any=true;
            if(used>MAX_MARKDOWN_CHARS)return true;
        }
        return false;
    }

    /** 모은 결과. draft는 성공일 때만 있고(식별자와 비용은 결과를 반영하는 쪽이 채운다), 아니면 failure에 작업의 errorCode가 있다. */
    public record Assembled(ObjectNode draft,String failure) { }

    /** pages[1..count]를 모은다. 비어 있는 칸(끝내지 못한 쪽)은 failed·TIMEOUT으로 본다. */
    public static Assembled assemble(ObjectMapper mapper,Page[] input,int count) {
        List<Page> pages=new ArrayList<>(count);
        for(int n=1;n<=count;n++)pages.add(n<input.length && input[n]!=null?input[n]:Page.failed(n,"TIMEOUT"));
        StringBuilder markdown=new StringBuilder();int used=0;boolean limited=false,any=false;long unknownBytes=0;
        var rows=mapper.createArrayNode();var mappings=mapper.createArrayNode();var unknown=mapper.createArrayNode();
        List<Page> settled=new ArrayList<>(count);
        for(Page page:pages) {
            Page p=page;
            if(limited)p=Page.failed(page.page(),"TEXT_LIMIT");
            else if("converted".equals(page.status())) {
                int add=length(page.markdown())+(any?SEPARATOR.length():0);
                if(used+add>MAX_MARKDOWN_CHARS) { limited=true;p=Page.failed(page.page(),"TEXT_LIMIT"); }
                else {
                    if(any)markdown.append(SEPARATOR);
                    int start=markdown.length();markdown.append(page.markdown());used+=add;any=true;
                    var mapping=mappings.addObject().put("page",page.page());mapping.putArray("region").add(0).add(0).add(1).add(1);
                    mapping.put("startOffset",start).put("endOffset",markdown.length()).put("quote",page.markdown()).put("status","unverified");
                    for(Unknown u:page.unknown()) {
                        long bytes=utf8(u.reason())+utf8(u.hint())+48;
                        if(unknownBytes+bytes>MAX_UNKNOWN_BYTES)break;
                        unknownBytes+=bytes;unknown.addObject().put("page",page.page()).put("reason",u.reason()).put("hint",u.hint());
                    }
                }
            }
            settled.add(p);
            var row=rows.addObject().put("page",p.page()).put("status",p.status());
            if(p.errorCode()==null)row.putNull("errorCode");else row.put("errorCode",p.errorCode());
            row.put("route","handwriting");
        }
        if(!any) {
            String failure=settled.stream().filter(p->"failed".equals(p.status())).map(Page::errorCode).findFirst().orElse("NO_TEXT");
            return new Assembled(null,failure);
        }
        String body=markdown.toString();
        var draft=mapper.createObjectNode().put("markdown",body).put("markdownSha256",AiResponseValidator.hash(body));
        draft.set("pages",rows);draft.set("mappings",mappings);draft.set("unknownRegions",unknown);
        return new Assembled(draft,null);
    }
}
