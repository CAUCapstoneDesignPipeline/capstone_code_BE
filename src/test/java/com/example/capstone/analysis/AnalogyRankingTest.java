package com.example.capstone.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import com.example.capstone.analysis.worker.AnalogyRanking;
import static org.junit.jupiter.api.Assertions.*;

/** 후보 순위가 실험 구현(AI experiments/analogy redesign.py의 rank_candidates·rank_gen·rrf_fuse)과 같은 계산인지 손으로 계산한 값으로 본다. */
class AnalogyRankingTest {
    static final float[] QUERY={1,0,0};
    // 후보 위치 0..3. 질의와의 코사인 0.6, 0.8, 0, 0.8 (1과 3은 동점).
    static final List<float[]> CANDIDATES=List.of(new float[]{0.6f,0.8f,0},new float[]{0.8f,0.6f,0},new float[]{0,0,1},new float[]{0.8f,0,0.6f});
    // 가상 대응 글 둘. 후보마다 최댓값은 0.8, 0.6, 1.0, 0.6 (1과 3은 동점).
    static final List<float[]> GENERATED=List.of(new float[]{0,0,1},new float[]{0,1,0});

    @Test void originalOrderIsCosineDescendingWithEarlierCandidateFirstOnTies() {
        assertEquals(List.of(1,3,0,2),AnalogyRanking.original(QUERY,CANDIDATES));
    }
    @Test void generatedOrderUsesTheBestOfSeveralGeneratedTexts() {
        assertEquals(List.of(2,0,1,3),AnalogyRanking.generated(GENERATED,CANDIDATES));
    }
    @Test void reciprocalRankFusionMatchesHandComputedScores() {
        // 1: 1/61+1/63=0.032266, 2: 1/64+1/61=0.032018, 0: 1/63+1/62=0.032002, 3: 1/62+1/64=0.031754
        assertEquals(List.of(1,2,0,3),AnalogyRanking.fuse(List.of(1,3,0,2),List.of(2,0,1,3),60));
        // 점수가 같으면 기준 순위가 앞선 쪽이 먼저다.
        assertEquals(List.of(0,1),AnalogyRanking.fuse(List.of(0,1),List.of(1,0),60));
        assertEquals(List.of(1,0),AnalogyRanking.fuse(List.of(1,0),List.of(0,1),60));
    }
    @Test void finalOrderKeepsTheTopOnlyAndFallsBackToOriginalWithoutGeneratedTexts() {
        assertEquals(List.of(1,2),AnalogyRanking.order(QUERY,GENERATED,CANDIDATES,2));
        assertEquals(List.of(1,3,0),AnalogyRanking.order(QUERY,List.of(),CANDIDATES,3));
        assertEquals(4,AnalogyRanking.order(QUERY,GENERATED,CANDIDATES,50).size());
    }
    @Test void cardSimilarityIsTheBestGeneratedCosineOrTheParagraphCosine() {
        assertEquals(0.8,AnalogyRanking.similarity(QUERY,GENERATED,CANDIDATES.get(0)),1e-6);
        assertEquals(0.6,AnalogyRanking.similarity(QUERY,List.of(),CANDIDATES.get(0)),1e-6);
    }

    /**
     * 후보를 나눠 받는 순위(TopK)가 전체를 한 번에 줄 세운 순위(order)와 같다. 후보가 남기는 수(k+2·limit)보다 많아 두 번째로 받아야 하는 경우,
     * 동점이 많은 경우(성분을 작은 정수로 둔다), 가상 대응 글이 없는 질의가 섞인 경우를 함께 본다.
     */
    @Test void streamingTopKMatchesTheFullOrder() {
        var random=new Random(207);int recounted=0;
        for(int round=0;round<40;round++) {
            int dimensions=round%2==0?4:16,count=round<10?random.nextInt(60):200+random.nextInt(900),limit=round%3==0?50:1+random.nextInt(60);
            var candidates=new ArrayList<float[]>();for(int i=0;i<count;i++) candidates.add(vector(random,dimensions,round%4==0));
            var queries=new ArrayList<float[]>();var generated=new ArrayList<List<float[]>>();
            for(int q=0;q<3;q++) {
                queries.add(vector(random,dimensions,round%4==0));
                var texts=new ArrayList<float[]>();int n=q==2?0:1+random.nextInt(4);for(int g=0;g<n;g++) texts.add(vector(random,dimensions,round%4==0));
                generated.add(texts);
            }
            var top=new AnalogyRanking.TopK(queries,generated,limit);
            for(int i=0;i<count;i++) top.add(i,candidates.get(i));
            if(top.secondPass()) { recounted++;for(int i=0;i<count;i++) top.recount(i,candidates.get(i)); }
            var result=top.result();
            for(int q=0;q<3;q++) {
                var expected=AnalogyRanking.order(queries.get(q),generated.get(q),candidates,limit);
                assertEquals(expected,result.get(q).stream().map(s->(int)s.key()).toList(),"round "+round+" query "+q);
                for(var scored:result.get(q)) assertEquals(AnalogyRanking.similarity(queries.get(q),generated.get(q),candidates.get((int)scored.key())),scored.similarity());
            }
        }
        assertTrue(recounted>=20,"두 번째로 받는 경우를 충분히 본다: "+recounted);
    }
    private static float[] vector(Random random,int dimensions,boolean coarse) {
        float[] v=new float[dimensions];for(int i=0;i<dimensions;i++) v[i]=coarse?random.nextInt(3)-1:(float)random.nextGaussian();
        return v;
    }
}
