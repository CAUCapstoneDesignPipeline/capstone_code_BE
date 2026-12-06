package com.example.capstone.link.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 폴더 동기화의 한도(#216). 앱은 동기화를 시작할 때 받은 값(NoteLinkSync.limits)을 따르므로 서버에서만 바꾸면 된다.
 * 본문 한도(1,000,000자)와 분석 한도(50,000자)는 노트·분석의 기존 규칙과 같은 값이라 설정으로 두지 않는다.
 * 1보다 작은 값은 1로 맞춘다.
 */
@ConfigurationProperties("capstone.note-link")
public record NoteLinkProperties(
        @DefaultValue("200") int maxFilesPerRequest,
        @DefaultValue("4194304") int maxRequestBytes,
        @DefaultValue("5000") int maxNotes) {
    /** 노트 본문 한도(TextValidation.body)와 같다. */
    public static final int MAX_BODY_CHARS = 1_000_000;
    /** 분석할 수 있는 본문 길이(AnalysisWorkService)와 같다. */
    public static final int MAX_ANALYZABLE_CHARS = 50_000;
    /** 계정당 연결 수. */
    public static final int MAX_LINKS = 10;

    public int filesPerRequest() { return Math.max(1, maxFilesPerRequest); }
    public int requestBytes() { return Math.max(1, maxRequestBytes); }
    public int notes() { return Math.max(1, maxNotes); }
}
