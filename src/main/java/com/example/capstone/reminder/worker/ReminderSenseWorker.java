package com.example.capstone.reminder.worker;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.example.capstone.analysis.config.AiExecutionProperties;
import com.example.capstone.reminder.config.ReminderSenseProperties;
import com.example.capstone.reminder.repository.ReminderSenseRunRepository;
import com.example.capstone.reminder.service.ReminderSenseQueue;
import com.example.capstone.reminder.service.ReminderSenseService;

/**
 * 다른 뜻 판정 전용 worker(docs #77, api/rules.md "판정 흐름"). 분석 worker·추천 worker와 따로 자기 스레드에서 대기 행을 하나씩 선점해 끝까지 돌린다.
 * <ul>
 *   <li>판정 사용 설정(sense.decision.enabled)이 꺼져 있으면 tick과 {@link #runOne}이 설정만 보고 돌아온다. DB를 보지 않고(대기 행을 집지 않고 표시가 끊긴
 *       실행도 닫지 않는다) AI도 부르지 않는다.</li>
 *   <li>분석 worker의 스위치(capstone.ai.execution.worker-enabled)가 꺼져 있으면 tick은 돌지 않는다(추천 worker와 같다).</li>
 *   <li>실행 중에는 heartbeat(기본 10초)마다 살아 있다는 표시(60초)를 늘린다. 표시를 잃으면(새 분석이 다시 대기로 돌렸거나 노트가 지워짐) 실행이 다음
 *       확인에서 멈추고 나가 있던 호출을 끊는다.</li>
 *   <li>서버가 내려갈 때는 새 실행을 선점하지 않고 돌던 실행을 멈춘 뒤 그 행을 바로 대기로 되돌린다(되돌린 횟수는 올리지 않는다). 곧 멈추지 않으면
 *       표시가 끊긴 뒤 다음 선점이 되돌린다.</li>
 * </ul>
 */
@Component
public class ReminderSenseWorker {
    private static final Logger log = LoggerFactory.getLogger(ReminderSenseWorker.class);
    /** 서버가 내려갈 때 돌던 실행이 멈추기를 기다리는 시간. */
    static final long STOP_WAIT_SECONDS = 5;
    private final ReminderSenseService runs;
    private final ReminderSenseQueue queue;
    private final AiExecutionProperties execution;
    private final ReminderSenseProperties properties;
    private volatile ReminderSenseService.Claimed current;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final ExecutorService runner = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon(true).name("reminder-sense-worker").factory());
    private final ScheduledExecutorService heartbeats =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("reminder-sense-heartbeat").factory());

    public ReminderSenseWorker(ReminderSenseService runs, ReminderSenseQueue queue, AiExecutionProperties execution, ReminderSenseProperties properties) {
        this.runs = runs;
        this.queue = queue;
        this.execution = execution;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${capstone.ai.execution.poll-ms:1000}", initialDelayString = "${capstone.ai.execution.poll-ms:1000}")
    public void tick() {
        if (!queue.enabled() || closing.get() || !execution.workerEnabled() || !scheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            runner.execute(() -> {
                try {
                    while (runOne()) {
                        // 대기 행이 남아 있는 동안 이어 돈다
                    }
                } finally {
                    scheduled.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            scheduled.set(false);
        }
    }

    /** 실행 하나를 선점해 끝까지 돌린다. 선점한 것이 있으면(바로 닫은 것 포함) true다. 예외를 던지지 않는다. */
    public boolean runOne() {
        if (!queue.enabled() || closing.get() || !busy.compareAndSet(false, true)) {
            return false;
        }
        try {
            ReminderSenseService.Claimed run;
            try {
                run = runs.claim();
            } catch (RuntimeException failure) {
                log.warn("다른 뜻 판정 실행을 선점하지 못했다: {}", failure.getClass().getName());
                return false;
            }
            if (run == null) {
                return false;
            }
            if (run.closed() != null) {
                return true;
            }
            current = run;
            ScheduledFuture<?> heartbeat = null;
            try {
                long every = properties.heartbeatInterval().toMillis();
                heartbeat = heartbeats.scheduleAtFixedRate(beat(run), every, every, TimeUnit.MILLISECONDS);
                if (closing.get()) {
                    run.abandon();
                }
                runs.run(run);
            } catch (java.util.concurrent.RejectedExecutionException closed) {
                run.abandon();
            } catch (RuntimeException failure) {
                log.warn("다른 뜻 판정 실행을 닫지 못했다: {} run={}", failure.getClass().getName(), run.runId());
            } finally {
                if (heartbeat != null) {
                    heartbeat.cancel(false);
                }
                current = null;
            }
            return true;
        } finally {
            busy.set(false);
        }
    }

    /** 살아 있다는 표시를 늘린다. 잃었다고 확인되면 바로 놓고, 늘리다 예외가 나면 마지막으로 늘린 때부터 표시의 길이가 지나기 전까지는 다음 차례에 다시 해 본다. */
    private Runnable beat(ReminderSenseService.Claimed run) {
        AtomicLong last = new AtomicLong(System.nanoTime());
        return () -> {
            try {
                if (runs.heartbeat(run)) {
                    last.set(System.nanoTime());
                } else {
                    run.abandon();
                }
            } catch (RuntimeException failure) {
                if (System.nanoTime() - last.get() >= TimeUnit.SECONDS.toNanos(ReminderSenseRunRepository.LEASE_SECONDS)) {
                    run.abandon();
                }
            }
        };
    }

    @PreDestroy
    void close() {
        closing.set(true);
        var run = current;
        if (run != null) {
            run.abandon();
        }
        runner.shutdown();
        // 실행은 다음 확인(호출 중이면 0.1초 안)에서 멈춘다. 잠깐 기다려도 끝나지 않으면 표시가 끊긴 뒤 다음 선점이 되돌린다.
        boolean stopped = !busy.get();
        try {
            for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(STOP_WAIT_SECONDS); !stopped && System.nanoTime() - until < 0; stopped = !busy.get()) {
                Thread.sleep(50);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        heartbeats.shutdownNow();
        if (run != null && stopped) {
            try {
                runs.release(run);
            } catch (RuntimeException failure) {
                log.warn("내려가며 다른 뜻 판정 실행을 대기로 되돌리지 못했다: {} run={}", failure.getClass().getName(), run.runId());
            }
        }
    }
}
