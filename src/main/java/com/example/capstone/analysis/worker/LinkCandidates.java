package com.example.capstone.analysis.worker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.example.capstone.analysis.client.AiLinkReferences;

/**
 * 연결형 카드의 후보 찾기와 순위(api/rules.md "연결형 카드" 3·6단계). AI는 사용자의 노트 전체를 받지 않으므로 BE가 문장 색인에서 짝을 찾는다.
 * 지금 노트의 문장(앞에서부터 querySentences개)마다 다른 노트의 문장에서 신호 셋 가운데 하나라도 있는 짝을 찾는다:
 * <ul>
 *   <li>공유 낱말: 두 문장의 terms 가운데, 그 사용자 문장 색인에서 2~25개 문장에 나오는 낱말이 2개 이상 겹친다.</li>
 *   <li>공통 키워드: 두 문장이 같은 키워드의 이름이나 별칭(3자 이상)을 함께 언급한다. 그 이름을 언급한 문장이 2~40개일 때만 센다.</li>
 *   <li>임베딩 근접: 코사인 상위 neighbors개 이웃 가운데 minCosine 이상.</li>
 * </ul>
 * 순위는 신호가 겹친 수가 많은 쌍이 앞이고, 같으면 코사인이 큰 쌍, 그다음 지문 순이다. 문장마다 perSentence개, 모두 pairLimit개까지 남긴다.
 * 같은 노트의 문장끼리는 잇지 않고, excluded의 쌍 지문(이미 답한 쌍)은 뺀다. 입력은 모두 한 사용자의 문장이어야 한다(부르는 쪽이 사용자 범위로 읽는다).
 */
public final class LinkCandidates {
    static final int TERM_MIN=2,TERM_MAX=25,KEYWORD_MIN=2,KEYWORD_MAX=40,NAME_MIN=3,SHARED_TERMS=2;
    private LinkCandidates() { }

    /** 문장 색인의 문장 하나. vector는 L2 정규화된 임베딩이다. */
    public record Sentence(UUID id,UUID noteId,int noteVersion,String noteTitle,int ordinal,String keyword,List<String> aliases,String text,
            int startOffset,int endOffset,String quote,List<String> terms,float[] vector) {
        public Sentence { aliases=List.copyOf(aliases);terms=List.copyOf(terms); }
        /** 키워드의 이름과 별칭 가운데 3자 이상(소문자). */
        Set<String> names() {
            var out=new HashSet<String>();
            for(String name:concat(keyword,aliases)) { String lower=name.toLowerCase(Locale.ROOT).strip();if(lower.codePointCount(0,lower.length())>=NAME_MIN) out.add(lower); }
            return out;
        }
        private static List<String> concat(String first,List<String> rest) { var out=new ArrayList<String>();out.add(first);out.addAll(rest);return out; }
    }
    /** 후보 쌍. a는 지금 노트의 문장이다. signals는 겹친 신호 수(1~3)다. */
    public record Pair(Sentence a,Sentence b,int signals,double cosine,String fingerprint) { }
    /** 순위: 신호 수 내림차순, 코사인 내림차순, 지문 오름차순. */
    public static final Comparator<Pair> ORDER=Comparator.comparingInt(Pair::signals).reversed()
            .thenComparing(Comparator.comparingDouble(Pair::cosine).reversed()).thenComparing(Pair::fingerprint);

    public record Limits(int querySentences,int perSentence,int pairLimit,int neighbors,double minCosine) { }

    /**
     * 후보 쌍을 순위대로 준다. query는 지금 노트의 문장(순번 순), all은 그 사용자의 문장 색인 전부(지금 노트 포함)다.
     * 낱말·키워드의 문장 수는 all로 센다.
     */
    public static List<Pair> find(UUID note,List<Sentence> query,Collection<Sentence> all,Set<String> excluded,Limits limits) {
        List<Sentence> others=all.stream().filter(s->!s.noteId().equals(note)).toList();
        if(query.isEmpty() || others.isEmpty()) return List.of();
        // 낱말마다 나오는 문장 수, 이름마다 언급한 문장.
        Map<String,Integer> termCount=new HashMap<>();
        for(Sentence s:all) for(String term:new HashSet<>(s.terms())) termCount.merge(term,1,Integer::sum);
        Set<String> names=new HashSet<>();all.forEach(s->names.addAll(s.names()));
        Map<String,Set<UUID>> mentions=new HashMap<>();
        for(Sentence s:all) { String lower=s.text().toLowerCase(Locale.ROOT);for(String name:names) if(lower.contains(name)) mentions.computeIfAbsent(name,k->new HashSet<>()).add(s.id()); }
        mentions.values().removeIf(set->set.size()<KEYWORD_MIN || set.size()>KEYWORD_MAX);

        var chosen=new LinkedHashMap<String,Pair>();
        for(Sentence a:query.stream().limit(limits.querySentences()).toList()) {
            // 임베딩 이웃: 코사인 상위 neighbors개 가운데 minCosine 이상.
            var cosines=new HashMap<UUID,Double>();for(Sentence b:others) cosines.put(b.id(),cosine(a.vector(),b.vector()));
            Set<UUID> near=new HashSet<>();
            others.stream().sorted(Comparator.comparingDouble((Sentence b)->cosines.get(b.id())).reversed().thenComparing(b->b.id().toString()))
                    .limit(limits.neighbors()).filter(b->cosines.get(b.id())>=limits.minCosine()).forEach(b->near.add(b.id()));
            var mine=new ArrayList<Pair>();
            for(Sentence b:others) {
                int signals=0;
                if(sharedTerms(a,b,termCount)) signals++;
                if(sharedKeyword(a,b,mentions)) signals++;
                if(near.contains(b.id())) signals++;
                if(signals==0) continue;
                String fingerprint=AiLinkReferences.fingerprint(a.id().toString(),b.id().toString());
                if(excluded.contains(fingerprint)) continue;
                mine.add(new Pair(a,b,signals,cosines.get(b.id()),fingerprint));
            }
            mine.sort(ORDER);
            for(Pair pair:mine.subList(0,Math.min(limits.perSentence(),mine.size()))) chosen.putIfAbsent(pair.fingerprint(),pair);
        }
        var out=new ArrayList<>(chosen.values());out.sort(ORDER);
        return out.subList(0,Math.min(limits.pairLimit(),out.size()));
    }
    private static boolean sharedTerms(Sentence a,Sentence b,Map<String,Integer> counts) {
        Set<String> right=new HashSet<>(b.terms());int shared=0;
        for(String term:new HashSet<>(a.terms())) {
            int count=counts.getOrDefault(term,0);
            if(right.contains(term) && count>=TERM_MIN && count<=TERM_MAX && ++shared>=SHARED_TERMS) return true;
        }
        return false;
    }
    private static boolean sharedKeyword(Sentence a,Sentence b,Map<String,Set<UUID>> mentions) {
        for(Set<UUID> ids:mentions.values()) if(ids.contains(a.id()) && ids.contains(b.id())) return true;
        return false;
    }
    /** 두 정규화된 벡터의 코사인. 벡터가 없으면 0이다. */
    static double cosine(float[] left,float[] right) {
        if(left==null || right==null || left.length!=right.length) return 0;
        double dot=0;for(int i=0;i<left.length;i++) dot+=left[i]*right[i];
        return dot;
    }
}
