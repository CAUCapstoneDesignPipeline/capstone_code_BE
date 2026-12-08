package com.example.capstone.link.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 폴더 동기화의 한도(#216). 앱은 동기화를 시작할 때 받은 값(NoteLinkSync.limits)을 따르므로 서버에서만 바꾸면 된다.
 * 본문 한도(1,000,000자)와 분석 한도(50,000자)는 노트·분석의 기존 규칙과 같은 값이라 설정으로 두지 않는다.
 * 1보다 작은 값은 1로 맞춘다.
 * <ul>
 *   <li>maxFolderDepth: 경로의 폴더 단계 수 상한. 넘는 경로는 형식 오류(400)다. 폴더 하나가 주제 하나가 되므로 경로 하나가 만드는 주제 수를 묶는다.</li>
 *   <li>maxNewTopicsPerRequest: 파일 보내기 한 요청이 새로 만들 수 있는 주제 수. 넘으면 413이고 그 요청은 반영하지 않는다.</li>
 *   <li>maxTopics: 동기화가 새 주제를 만들 때 계정의 주제 수 상한. 넘게 되면 413이다. 직접 만드는 주제는 이 한도를 보지 않는다.</li>
 *   <li>maxAccountNotes: 계정의 연결된 노트(출처 folder, 연결을 끊고 남긴 노트 포함) 수 상한. 끊고 다시 연결해 노트 한도를 비켜 가지 못하게 한다.</li>
 * </ul>
 */
@ConfigurationProperties("capstone.note-link")
public record NoteLinkProperties(
        @DefaultValue("200") int maxFilesPerRequest,
        @DefaultValue("4194304") int maxRequestBytes,
        @DefaultValue("5000") int maxNotes,
        @DefaultValue("10") int maxFolderDepth,
        @DefaultValue("200") int maxNewTopicsPerRequest,
        @DefaultValue("2000") int maxTopics,
        @DefaultValue("50000") int maxAccountNotes) {
    /** 노트 본문 한도(TextValidation.body)와 같다. */
    public static final int MAX_BODY_CHARS = 1_000_000;
    /** 분석할 수 있는 본문 길이(AnalysisWorkService)와 같다. */
    public static final int MAX_ANALYZABLE_CHARS = 50_000;
    /** 계정당 연결 수. */
    public static final int MAX_LINKS = 10;

    public int filesPerRequest() { return Math.max(1, maxFilesPerRequest); }
    public int requestBytes() { return Math.max(1, maxRequestBytes); }
    public int notes() { return Math.max(1, maxNotes); }
    public int folderDepth() { return Math.max(1, maxFolderDepth); }
    public int newTopicsPerRequest() { return Math.max(1, maxNewTopicsPerRequest); }
    public int topics() { return Math.max(1, maxTopics); }
    public int accountNotes() { return Math.max(1, maxAccountNotes); }
}
