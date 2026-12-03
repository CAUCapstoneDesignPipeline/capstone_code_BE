package com.example.capstone.analysis.worker;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

/**
 * 분석 단계의 AI 호출을 가상 스레드로 동시에 보낸다. 동시에 나가는 수는 AiHttpClient의 자리 수가 제한한다.
 * 실패해도 다른 호출을 끊지 않고 모두 끝날 때까지 기다린 뒤, 입력 순서로 첫 실패를 던진다(같은 입력이면 같은 실패).
 */
final class Concurrent {
    private Concurrent() { }
    static <T> Future<T> start(Callable<T> task) {
        var future=new FutureTask<>(task);Thread.ofVirtual().name("analysis-call").start(future);return future;
    }
    static <T> T join(Future<T> future) {
        try { return future.get(); }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt();throw new IllegalStateException(interrupted); }
        catch(ExecutionException failed) {
            if(failed.getCause() instanceof RuntimeException runtime) throw runtime;
            if(failed.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(failed.getCause());
        }
    }
    /** 결과는 입력 순서다. */
    static <T> List<T> all(List<Callable<T>> tasks) {
        var futures=tasks.stream().map(Concurrent::start).toList();var out=new ArrayList<T>(tasks.size());RuntimeException first=null;
        for(var future:futures) {
            try { out.add(join(future)); } catch(RuntimeException failure) { if(first==null) first=failure; }
        }
        if(first!=null) throw first;
        return out;
    }
}
