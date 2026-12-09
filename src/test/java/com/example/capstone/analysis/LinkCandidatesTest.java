package com.example.capstone.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import com.example.capstone.analysis.client.AiLinkReferences;
import com.example.capstone.analysis.worker.LinkCandidates;
import com.example.capstone.analysis.worker.LinkCandidates.Pair;
import com.example.capstone.analysis.worker.LinkCandidates.Sentence;
import static org.junit.jupiter.api.Assertions.*;

/** 연결형 카드의 후보 찾기와 순위(api/rules.md "연결형 카드" 3·6단계). 신호 셋, 상한, 같은 노트와 이미 답한 쌍 빼기, 순서. */
class LinkCandidatesTest {
    private static final LinkCandidates.Limits LIMITS=new LinkCandidates.Limits(40,6,60,20,0.5);
    private final UUID current=UUID.randomUUID(),other=UUID.randomUUID(),third=UUID.randomUUID();

    @Test void eachSignalAloneMakesACandidateAndOverlapRanksFirst() {
        Sentence a=sentence(current,0,"재전송","클라이언트는 응답 시간이 초과되면 같은 요청을 재전송한다",vector(1,0));
        Sentence terms=sentence(other,0,"재시도","재시도는 응답 시간이 초과되면 요청을 다시 보내는 정책이다",vector(0,1));   // 응답, 시간이 … 공유 낱말
        Sentence keyword=sentence(third,0,"멱등성","멱등성은 같은 요청을 재전송해도 결과가 같다는 성질이다",vector(0,1));      // 재전송을 언급
        Sentence near=sentence(third,1,"데드락","데드락은 잠금을 서로 기다리며 멈춘 상태다",vector(0.8,0.6));                   // 코사인 0.8
        Sentence nothing=sentence(other,1,"정렬","병합 정렬은 배열을 반으로 나눠 정렬한 뒤 합친다",vector(0,1));
        Sentence both=sentence(other,2,"타임아웃","타임아웃이 지나면 응답 시간이 초과되어 요청을 재전송한다",vector(0.9,0.43588989));
        var all=List.of(a,terms,keyword,near,nothing,both);
        List<Pair> pairs=LinkCandidates.find(current,List.of(a),all,Set.of(),LIMITS);
        assertEquals(List.of(both.id(),near.id(),terms.id(),keyword.id()).subList(0,2),pairs.stream().map(p->p.b().id()).toList().subList(0,2),"신호가 겹친 쌍과 코사인이 큰 쌍이 앞이다");
        assertEquals(Set.of(both.id(),near.id(),terms.id(),keyword.id()),pairs.stream().map(p->p.b().id()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(pairs.getFirst().signals()>=2);
        for(Pair p:pairs) assertEquals(AiLinkReferences.fingerprint(p.a().id().toString(),p.b().id().toString()),p.fingerprint());
    }
    @Test void sameNoteAnsweredPairsAndLowCosineAreLeftOut() {
        Sentence a=sentence(current,0,"재전송","클라이언트는 응답 시간이 초과되면 같은 요청을 재전송한다",vector(1,0));
        Sentence sibling=sentence(current,1,"타임아웃","타임아웃이 지나면 응답 시간이 초과되어 요청을 재전송한다",vector(1,0));
        Sentence far=sentence(other,0,"정렬","병합 정렬은 배열을 반으로 나눠 정렬한 뒤 합친다",vector(0.4,0.9165));      // 0.4 < 0.5
        Sentence answered=sentence(other,1,"재시도","재시도는 응답 시간이 초과되면 요청을 다시 보내는 정책이다",vector(1,0));
        var pairs=LinkCandidates.find(current,List.of(a,sibling),List.of(a,sibling,far,answered),
                Set.of(AiLinkReferences.fingerprint(answered.id().toString(),a.id().toString())),LIMITS);
        assertTrue(pairs.stream().noneMatch(p->p.b().noteId().equals(current)),"같은 노트의 문장끼리는 잇지 않는다");
        assertTrue(pairs.stream().noneMatch(p->p.b().equals(far)));
        assertTrue(pairs.stream().noneMatch(p->p.a().equals(a) && p.b().equals(answered)),"이미 답한 쌍은 뺀다");
        assertTrue(pairs.stream().anyMatch(p->p.a().equals(sibling) && p.b().equals(answered)),"다른 문장과의 쌍은 남는다");
    }
    @Test void perSentenceAndRunLimitsHold() {
        var all=new ArrayList<Sentence>();var query=new ArrayList<Sentence>();
        for(int i=0;i<15;i++) { Sentence q=sentence(current,i,"질의"+i,"질의 문장 "+i+"번은 응답 시간이 초과되면 요청을 다룬다",vector(1,0));query.add(q);all.add(q); }
        for(int i=0;i<10;i++) all.add(sentence(other,i,"상대"+i,"상대 문장 "+i+"번도 응답 시간이 초과되면 요청을 다룬다",vector(1,0)));
        var pairs=LinkCandidates.find(current,query,all,Set.of(),LIMITS);
        assertEquals(60,pairs.size());
        for(Sentence q:query) assertTrue(pairs.stream().filter(p->p.a().equals(q)).count()<=6);
        var sorted=new ArrayList<>(pairs);sorted.sort(LinkCandidates.ORDER);assertEquals(sorted,pairs);
    }

    private static Sentence sentence(UUID note,int ordinal,String keyword,String text,float[] vector) {
        return new Sentence(AiLinkReferences.sentenceId(note,keyword,text),note,1,"노트",ordinal,keyword,List.of(),text,0,text.length(),text,AiLinkReferences.terms(text),vector);
    }
    private static float[] vector(double x,double y) {
        double norm=Math.sqrt(x*x+y*y);float[] v=new float[1024];v[0]=(float)(x/norm);v[1]=(float)(y/norm);return v;
    }
}
