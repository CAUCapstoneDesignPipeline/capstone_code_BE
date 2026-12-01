package com.example.capstone.mcp.lecture;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * 강의 노트 정리 규칙 원문(mcp/guides/lecture_notes.md). 규칙을 바꿀 때는 이 파일만 고치면 된다.
 * guideVersion은 원문의 SHA-256 앞 12자리라 규칙이 바뀌면 같이 바뀐다.
 */
@Component
@ConditionalOnBooleanProperty("capstone.mcp.enabled")
public class LectureGuide {

    public static final String KIND = "lecture_notes";
    private static final String PATH = "mcp/guides/lecture_notes.md";

    private final String text;
    private final String version;

    public LectureGuide() {
        try (InputStream in = new ClassPathResource(PATH).getInputStream()) {
            this.text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException("MCP guide not found: " + PATH, exception);
        }
        this.version = digest(text);
    }

    public String text() {
        return text;
    }

    public String version() {
        return version;
    }

    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 12);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
