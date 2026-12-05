package com.example.capstone.analysis.worker;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.stream.IntStream;

/**
 * 비슷한 개념 추천의 후보 순위(AI experiments/analogy의 redesign.py Ranker·rrf_fuse와 같은 계산).
 * 후보는 목록 안 위치(0부터)로 가리키고, 목록은 문서 순서(노트, 문단 순번)라 동점은 앞의 후보가 앞선다.
 * <ol>
 * <li>기준 순위: 질의 문단 임베딩과의 코사인 내림차순.</li>
 * <li>가상 대응 순위: 가상 대응 글 여러 개와의 코사인 가운데 최댓값 내림차순.</li>
 * <li>합친 순위: 1/(k+기준 순위) + 1/(k+가상 대응 순위) 내림차순(k=60, 순위는 1부터), 동점은 기준 순위가 앞선 쪽.</li>
 * </ol>
 * 가상 대응 글이 없으면 기준 순위만 쓴다.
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
}
