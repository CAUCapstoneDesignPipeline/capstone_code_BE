package com.example.capstone.conversion.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 필기 변환(#238, docs #73)의 실행 설정. 이름과 기본값은 docs의 development/ocr-runtime-configuration.md를 따른다.
 * <ul>
 *   <li>pageConcurrency: 작업 하나가 AI 서버에 동시에 보내는 쪽 수(1~8, 기본 1).</li>
 *   <li>jobConcurrency: 동시에 도는 필기 변환 작업 수(1~4, 기본 1). 글자 층 변환의 worker와 다른 실행 자리다.</li>
 *   <li>queueSeconds: 작업이 실행 자리를 기다릴 수 있는 시간(60~86400, 기본 1800). 넘으면 failed·TIMEOUT이다.</li>
 *   <li>renderSeconds: 쪽 하나를 그리는 별도 프로세스의 시간 제한(1~120, 기본 30). 남은 마감이 더 짧으면 그만큼만 기다린다.</li>
 *   <li>renderHeapMb: 그 프로세스의 힙 상한(128~1024, 기본 256). 올릴 때의 검증 프로세스와 같은 값이다.</li>
 * </ul>
 * 범위를 벗어난 값과 job-concurrency × page-concurrency가 4를 넘는 조합은 시작할 때 거절한다.
 */
@ConfigurationProperties("capstone.conversion.handwriting")
public record HandwritingProperties(@DefaultValue("1") int pageConcurrency,@DefaultValue("1") int jobConcurrency,@DefaultValue("1800") int queueSeconds,
        @DefaultValue("30") int renderSeconds,@DefaultValue("256") int renderHeapMb) {
    /** 필기의 길에 붙이는 작업의 engineRevision. 쪽을 그리고 이어 붙이는 방법이 바뀌면 올린다(rules.md "결과"). */
    public static final String ENGINE_REVISION="handwriting-pages-1";
    /** 마감: 처음 꺼낸 때부터 300초에 쪽마다 60초. 마감 30초 전부터 새 쪽을 보내지 않는다. */
    /** 동시에 도는 작업 수 × 작업 하나의 동시 쪽 수의 상한. */
    public static final int MAX_CONCURRENT_CALLS=4;
    public static final int BASE_SECONDS=300,PAGE_SECONDS=60,FINISH_MARGIN_SECONDS=30;
    public HandwritingProperties {
        if(pageConcurrency<1 || pageConcurrency>8)throw new IllegalArgumentException("capstone.conversion.handwriting.page-concurrency must be between 1 and 8");
        if(jobConcurrency<1 || jobConcurrency>4)throw new IllegalArgumentException("capstone.conversion.handwriting.job-concurrency must be between 1 and 4");
        // 동시에 AI로 나가는 쪽 호출은 응답(쪽 하나에 수 MiB의 이미지와 본문)을 본 JVM 힙에 들고 있다. 운영 컨테이너(1100m)에서 안전한 곱만 받는다.
        if(jobConcurrency*pageConcurrency>MAX_CONCURRENT_CALLS)throw new IllegalArgumentException("capstone.conversion.handwriting job-concurrency × page-concurrency must be at most "+MAX_CONCURRENT_CALLS);
        if(queueSeconds<60 || queueSeconds>86_400)throw new IllegalArgumentException("capstone.conversion.handwriting.queue-seconds must be between 60 and 86400");
        if(renderSeconds<1 || renderSeconds>120)throw new IllegalArgumentException("capstone.conversion.handwriting.render-seconds must be between 1 and 120");
        if(renderHeapMb<128 || renderHeapMb>1024)throw new IllegalArgumentException("capstone.conversion.handwriting.render-heap-mb must be between 128 and 1024");
    }
}
