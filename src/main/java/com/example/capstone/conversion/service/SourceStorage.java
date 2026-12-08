package com.example.capstone.conversion.service;

import java.io.InputStream;
import java.util.UUID;
import java.util.function.Predicate;

/** private 저장 backend 경계. 외부 URL/원본 파일명은 객체 식별자로 받지 않는다. */
public interface SourceStorage {
    record Stored(UUID key,String type,String hash,long bytes,int pages) { }
    boolean configured();
    Stored put(InputStream input,String declaredMediaType);
    byte[] read(UUID key,String expectedHash,long expectedBytes);
    /**
     * 크기와 해시를 먼저 확인한 뒤 처음부터 읽는 스트림을 연다. 파일 전체를 메모리에 올리지 않는다(내려받기용).
     * 확인과 읽기가 같은 열린 파일을 쓰므로 그 사이에 원본이 지워져도 확인한 내용을 읽는다.
     */
    java.io.InputStream open(UUID key,String expectedHash,long expectedBytes);
    boolean delete(UUID key);
    default void discard(Stored file) { delete(file.key()); }
    default void garbageCollect(Predicate<UUID> referenced) { }
}
