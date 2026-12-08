package com.example.capstone.conversion.config;

import org.springframework.stereotype.Component;
import com.example.capstone.conversion.service.PrivateSourceStorage;

/**
 * multipart 본문의 한도. spring.servlet.multipart(30MB/31MB)는 모든 경로에 걸리므로, 큰 본문은 원본을 받을 수 있는 서버의
 * POST /api/source-files에서만 받고 나머지는 이 기능 전의 한도(파일 10MB, 요청 11MB)를 지킨다({@link MultipartLimitFilter}).
 */
@Component
public class UploadLimits {
    /** 이 기능 전의 spring.servlet.multipart 값(10MB, 11MB). */
    public static final long LEGACY_FILE_BYTES=10L*1024*1024;
    public static final long LEGACY_REQUEST_BYTES=11L*1024*1024;
    /** 원본 한도(30MiB)와 multipart 머리·경계에 둔 1MiB 여유. application.yml의 30MB/31MB와 같다. */
    public static final long FILE_BYTES=PrivateSourceStorage.MAX_BYTES;
    public static final long REQUEST_BYTES=FILE_BYTES+1024*1024;

    private final ConversionProperties config;
    private final PrivateSourceStorage storage;

    public UploadLimits(ConversionProperties config,PrivateSourceStorage storage) { this.config=config;this.storage=storage; }

    /** 변환이 켜져 있고 원본 저장소가 갖춰져 업로드를 실제로 받을 수 있는 서버인지. 아니면 업로드는 503이고 큰 본문을 받을 까닭이 없다. */
    public boolean acceptsLargeUploads() { return config.enabled() && storage.configured(); }
    public long uploadFileBytes() { return acceptsLargeUploads()?FILE_BYTES:LEGACY_FILE_BYTES; }
    public long uploadRequestBytes() { return acceptsLargeUploads()?REQUEST_BYTES:LEGACY_REQUEST_BYTES; }
}
