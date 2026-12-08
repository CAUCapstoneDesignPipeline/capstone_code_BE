package com.example.capstone.note.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.global.validation.TextValidation;

/**
 * 팀이 직접 쓴 공개 가능한 CS 예시 노트 묶음. 저장소의 src/main/resources/example-notes에 두고
 * manifest.json이 과목(최상위 주제)과 노트 파일 목록을 정한다. 노트 파일은 첫 줄의 "# 제목" 뒤가 본문이다.
 * 개인 자료나 교재 문장을 옮기지 않고, 계정마다 같은 내용을 복사해 넣는다.
 */
@Component
public class ExampleNoteCatalog {
    private static final String ROOT = "example-notes/";
    public record Entry(String title, String body) { }
    public record Subject(String name, List<Entry> notes) { }
    public record Bundle(String set, List<Subject> subjects) {
        public int noteCount() { return subjects.stream().mapToInt(subject -> subject.notes().size()).sum(); }
    }

    private final ObjectMapper mapper;
    private volatile Bundle bundle;
    public ExampleNoteCatalog(ObjectMapper mapper) { this.mapper = mapper; }

    public Bundle bundle() {
        Bundle current = bundle;
        if (current == null) {
            synchronized (this) {
                if (bundle == null) { bundle = load(); }
                current = bundle;
            }
        }
        return current;
    }

    private Bundle load() {
        JsonNode manifest = mapper.readTree(read("manifest.json"));
        var subjects = new ArrayList<Subject>();
        for (JsonNode subject : manifest.path("subjects")) {
            var notes = new ArrayList<Entry>();
            for (JsonNode file : subject.path("notes")) { notes.add(entry(read(file.asString()))); }
            subjects.add(new Subject(TextValidation.title(subject.path("name").asString(), "name", "주제 이름", 50), List.copyOf(notes)));
        }
        return new Bundle(manifest.path("set").asString(), List.copyOf(subjects));
    }

    private Entry entry(String text) {
        String normalized = text.replace("\r\n", "\n");
        int end = normalized.indexOf('\n');
        String first = end < 0 ? normalized : normalized.substring(0, end);
        if (!first.startsWith("# ")) { throw new IllegalStateException("예시 노트의 첫 줄은 '# 제목'이어야 합니다."); }
        String body = end < 0 ? "" : normalized.substring(end + 1).strip();
        return new Entry(TextValidation.title(first.substring(2), "title", "제목", 200), TextValidation.body(body));
    }

    private static String read(String name) {
        try (InputStream in = new ClassPathResource(ROOT + name).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("예시 노트 묶음을 읽지 못했습니다: " + name, failure);
        }
    }
}
