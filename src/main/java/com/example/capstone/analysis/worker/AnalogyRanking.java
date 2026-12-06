package com.example.capstone.analysis.worker;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.stream.IntStream;

/**
 * 비슷한 개념 추천의 후보 순위(AI experiments/analogy의 redesign.py Ranker·rrf_fuse와 같은 계산).
 * 후보는 목록 안 위치(0부터)로 가리키고, 목록은 문서 순서(노트, 문단 순번)라 동점은 앞의 후보가 앞선다.
 * <ol>
 * <li>기준 순위: 질의 문단 임베딩과의 코사인 내림차순.</li>
 * <li>가상 대응 순위: 가상 대응 글 여러 개와의 코사인 가운데 최댓값 내림차순.</li>
 * <li>합친 순위: 1/(k+기준 순위) + 1/(k+가상 대응 순위) 내림차순(k=60, 순위는 1부터), 동점은 기준 순위가 앞선 쪽.</li>
 * </ol>
 * 가상 대응 글이 없으면 기준 순위만 쓴다. 후보가 많을 때는 {@link TopK}가 후보를 나눠 받으며 같은 결과를 낸다.
 */
public final class AnalogyRanking {
    public static final int RRF_K=60;
    private AnalogyRanking() { }

    public static double cosine(float[] a,float[] b) {
        double dot=0,na=0,nb=0;
        for(int i=0;i<a.length;i++) { dot+=(double)a[i]*b[i];na+=(double)a[i]*a[i];nb+=(double)b[i]*b[i]; }
        return na==0 || nb==0?0:dot/Math.sqrt(na*nb);
    }
    /** 기준 순위(후보 위치 목록). */
    public static List<Integer> original(float[] query,List<float[]> candidates) {
        double[] score=new double[candidates.size()];
        for(int i=0;i<score.length;i++) score[i]=cosine(query,candidates.get(i));
        return byScore(score);
    }
    /** 가상 대응 순위(후보 위치 목록). */
    public static List<Integer> generated(List<float[]> generated,List<float[]> candidates) {
        double[] score=new double[candidates.size()];
        for(int i=0;i<score.length;i++) score[i]=best(generated,candidates.get(i));
        return byScore(score);
    }
    /** 두 순위를 RRF로 합친다. */
    public static List<Integer> fuse(List<Integer> original,List<Integer> generated,int k) {
        var ro=new HashMap<Integer,Integer>();var rg=new HashMap<Integer,Integer>();
        for(int r=0;r<original.size();r++) ro.put(original.get(r),r+1);
        for(int r=0;r<generated.size();r++) rg.put(generated.get(r),r+1);
        var out=new ArrayList<>(original);
        out.sort(Comparator.comparingDouble((Integer c)->-(1.0/(k+ro.get(c))+1.0/(k+rg.get(c)))).thenComparingInt(ro::get));
        return out;
    }
    /** 질의 하나의 최종 순위에서 앞의 limit개. */
    public static List<Integer> order(float[] query,List<float[]> generated,List<float[]> candidates,int limit) {
        var base=original(query,candidates);
        var order=generated.isEmpty()?base:fuse(base,generated(generated,candidates),RRF_K);
        return order.subList(0,Math.min(limit,order.size()));
    }
    /** 카드 후보의 검색 유사도: 가상 대응 글과의 코사인 최댓값, 가상 대응 글이 없으면 두 문단 임베딩의 코사인. */
    public static double similarity(float[] query,List<float[]> generated,float[] candidate) {
        return generated.isEmpty()?cosine(query,candidate):best(generated,candidate);
    }
    private static double best(List<float[]> generated,float[] candidate) {
        double best=Double.NEGATIVE_INFINITY;for(float[] g:generated) best=Math.max(best,cosine(g,candidate));return best;
    }
    private static List<Integer> byScore(double[] score) {
        return IntStream.range(0,score.length).boxed().sorted(Comparator.comparingDouble((Integer i)->-score[i]).thenComparingInt(i->i)).toList();
    }

    /** 후보 하나의 두 점수. key는 후보 목록 안 순서(작을수록 앞)이고, generated는 가상 대응 글이 없으면 NaN이다. */
    public record Scored(long key,double original,double generated) {
        /** {@link #similarity}와 같은 값: 가상 대응 글이 있으면 그 코사인 최댓값, 없으면 문단 코사인. */
        public double similarity() { return Double.isNaN(generated)?original:generated; }
    }
    private static final Comparator<Scored> BY_ORIGINAL=Comparator.comparingDouble((Scored s)->-s.original()).thenComparingLong(Scored::key);
    private static final Comparator<Scored> BY_GENERATED=Comparator.comparingDouble((Scored s)->-s.generated()).thenComparingLong(Scored::key);

    /**
     * 후보를 나눠 받으며 질의마다 {@link #order}와 같은 앞의 limit개를 구한다. 후보 전체를 들지 않고 질의마다 기준 점수와 가상 대응 점수의
     * 상위 keep개(keep=k+2·limit)만 남기므로 메모리는 후보 수와 무관하다.
     * <p>
     * 두 상위 목록 어디에도 없는 후보는 두 순위가 모두 keep보다 뒤라 RRF 점수가 2/(k+keep+1) 이하이고, 이 값은 기준 순위 앞 limit개의
     * 점수(각각 1/(k+limit)보다 크다)보다 작다. 그래서 최종 앞 limit개는 두 목록을 합친 안에 있다. 한쪽 목록에만 든 후보는 다른 쪽 순위를
     * 모르므로, 후보를 한 번 더 받으며({@link #recount}) 그 후보보다 앞서는 후보 수를 센다.
     * <p>
     * 첫 번째로 모든 후보를 {@link #add}로 넣고, {@link #secondPass}가 true면 같은 후보를 {@link #recount}로 한 번 더 넣은 뒤
     * {@link #result}를 부른다. key는 order의 후보 위치처럼 목록 순서를 나타내야 한다(동점은 key가 작은 쪽이 앞선다).
     */
    public static final class TopK {
        private final List<float[]> queries;
        private final List<List<float[]>> generated;
        private final int limit,keep;
        private final List<PriorityQueue<Scored>> byOriginal=new ArrayList<>(),byGenerated=new ArrayList<>();
        private final List<Scored[]> needOriginal=new ArrayList<>(),needGenerated=new ArrayList<>();
        private final List<int[]> aheadOriginal=new ArrayList<>(),aheadGenerated=new ArrayList<>();
        private boolean counting;

        /** generated는 질의마다 가상 대응 글의 임베딩(없으면 빈 목록)이다. */
        public TopK(List<float[]> queries,List<List<float[]>> generated,int limit) {
            if(queries.size()!=generated.size()) throw new IllegalArgumentException("queries and generated differ in size");
            this.queries=List.copyOf(queries);this.generated=List.copyOf(generated);this.limit=limit;keep=RRF_K+2*limit;
            for(int q=0;q<queries.size();q++) { byOriginal.add(new PriorityQueue<>(BY_ORIGINAL.reversed()));byGenerated.add(new PriorityQueue<>(BY_GENERATED.reversed())); }
        }
        /** 첫 번째 받기. */
        public void add(long key,float[] candidate) {
            if(counting) throw new IllegalStateException("first pass is over");
            for(int q=0;q<queries.size();q++) {
                boolean hasGenerated=!generated.get(q).isEmpty();
                var scored=new Scored(key,cosine(queries.get(q),candidate),hasGenerated?best(generated.get(q),candidate):Double.NaN);
                offer(byOriginal.get(q),scored);
                if(hasGenerated) offer(byGenerated.get(q),scored);
            }
        }
        private void offer(PriorityQueue<Scored> top,Scored scored) { top.offer(scored);if(top.size()>keep) top.poll(); }
        /** 첫 번째 받기를 끝낸다. 한쪽 상위 목록에만 든 후보가 있어 다른 쪽 순위를 세야 하면 true다. */
        public boolean secondPass() {
            if(counting) throw new IllegalStateException("first pass is over");
            counting=true;boolean needed=false;
            for(int q=0;q<queries.size();q++) {
                var original=new HashMap<Long,Scored>();byOriginal.get(q).forEach(s->original.put(s.key(),s));
                var generatedTop=new HashMap<Long,Scored>();byGenerated.get(q).forEach(s->generatedTop.put(s.key(),s));
                Scored[] o=generatedTop.values().stream().filter(s->!original.containsKey(s.key())).sorted(BY_ORIGINAL).toArray(Scored[]::new);
                boolean hasGenerated=!generated.get(q).isEmpty();
                Scored[] g=original.values().stream().filter(s->hasGenerated && !generatedTop.containsKey(s.key())).sorted(BY_GENERATED).toArray(Scored[]::new);
                needOriginal.add(o);needGenerated.add(g);aheadOriginal.add(new int[o.length+1]);aheadGenerated.add(new int[g.length+1]);
                needed|=o.length>0 || g.length>0;
            }
            return needed;
        }
        /** 두 번째 받기: 순위를 모르는 후보보다 이 후보가 앞서면 센다. */
        public void recount(long key,float[] candidate) {
            if(!counting) throw new IllegalStateException("call secondPass first");
            for(int q=0;q<queries.size();q++) {
                Scored[] o=needOriginal.get(q),g=needGenerated.get(q);
                if(o.length>0) aheadOriginal.get(q)[firstBehind(o,new Scored(key,cosine(queries.get(q),candidate),Double.NaN),BY_ORIGINAL)]++;
                if(g.length>0) aheadGenerated.get(q)[firstBehind(g,new Scored(key,0,best(generated.get(q),candidate)),BY_GENERATED)]++;
            }
        }
        /** sorted(앞선 순)에서 candidate가 앞서는 첫 위치. 그 뒤의 후보도 모두 candidate보다 뒤다. */
        private static int firstBehind(Scored[] sorted,Scored candidate,Comparator<Scored> order) {
            int low=0,high=sorted.length;
            while(low<high) { int mid=(low+high)>>>1;if(order.compare(candidate,sorted[mid])<0) high=mid;else low=mid+1; }
            return low;
        }
        /** 질의마다 최종 순위 앞의 limit개(점수와 함께). */
        public List<List<Scored>> result() {
            if(!counting) secondPass();
            var out=new ArrayList<List<Scored>>();
            for(int q=0;q<queries.size();q++) {
                List<Scored> original=byOriginal.get(q).stream().sorted(BY_ORIGINAL).toList();
                if(generated.get(q).isEmpty()) { out.add(original.subList(0,Math.min(limit,original.size())));continue; }
                var ro=new HashMap<Long,Integer>();var rg=new HashMap<Long,Integer>();var all=new LinkedHashMap<Long,Scored>();
                for(int r=0;r<original.size();r++) { ro.put(original.get(r).key(),r+1);all.put(original.get(r).key(),original.get(r)); }
                List<Scored> generatedTop=byGenerated.get(q).stream().sorted(BY_GENERATED).toList();
                for(int r=0;r<generatedTop.size();r++) { rg.put(generatedTop.get(r).key(),r+1);all.putIfAbsent(generatedTop.get(r).key(),generatedTop.get(r)); }
                ranks(needOriginal.get(q),aheadOriginal.get(q),ro);ranks(needGenerated.get(q),aheadGenerated.get(q),rg);
                out.add(all.values().stream().sorted(Comparator.comparingDouble((Scored c)->-(1.0/(RRF_K+ro.get(c.key()))+1.0/(RRF_K+rg.get(c.key()))))
                        .thenComparingInt(c->ro.get(c.key()))).limit(limit).toList());
            }
            return out;
        }
        /** 앞서는 후보 수(누적)로 순위를 채운다. */
        private static void ranks(Scored[] sorted,int[] ahead,Map<Long,Integer> rank) {
            int count=0;for(int i=0;i<sorted.length;i++) { count+=ahead[i];rank.put(sorted[i].key(),count+1); }
        }
    }
}
