package com.example.capstone.conversion.service;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * 믿을 수 없는 파일을 여는 자식 JVM(올릴 때의 검증, 필기 변환의 쪽 렌더)의 자리. 서버 전체에서 한 번에 하나만 뜬다.
 * 자식마다 힙이 256MiB라 둘이 함께 뜨면 본 JVM 힙(컨테이너 1100m의 65%)과 합쳐 컨테이너 한도를 넘을 수 있기 때문이다.
 * 검증은 자리가 없으면 기다리지 않고 503이고, 렌더는 작업 마감 안에서 기다리되 쪽 하나를 그릴 때마다 놓는다(업로드 검증이 503이 되는 일을 줄인다).
 */
@Component
public class ChildProcessSlot {
    private final Semaphore slot=new Semaphore(1,true);
    public boolean tryAcquire() { return slot.tryAcquire(); }
    public boolean tryAcquire(long millis) throws InterruptedException { return millis>0 && slot.tryAcquire(millis,TimeUnit.MILLISECONDS); }
    public void release() { slot.release(); }
}
