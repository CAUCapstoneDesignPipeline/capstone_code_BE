package com.example.capstone.conversion.worker;

import java.io.InputStream;
import tools.jackson.databind.JsonNode;

/** 신뢰된 서버 adapter 확장점. 원본 경로는 외부 응답·로그에 노출하지 않는다. 구현체는 PdfTextConverter 하나이며 conversion.enabled가 켜진 서버에만 등록된다. */
public interface DocumentConverter {
    String engineRevision();
    default boolean configured() { return true; }
    byte[] convert(JsonNode request,InputStream privateSource) throws Exception;
    /** transport/일시 가용성 실패만 같은 논리 작업에서 제한 재시도한다. */
    class Retryable extends Exception { public Retryable() { super("Conversion temporarily unavailable"); } }
    /** 재시도해도 같은 결과인 실패. code는 작업의 errorCode로 그대로 나간다(대문자와 밑줄 40자 이내, 아니면 CONVERSION_FAILED). */
    class Failure extends Exception {
        private final String code;
        public Failure(String code) { super("Conversion failed");this.code=code!=null && code.matches("[A-Z_]{1,40}")?code:"CONVERSION_FAILED"; }
        public String code() { return code; }
    }
}
