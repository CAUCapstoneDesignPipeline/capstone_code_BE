package com.example.capstone.note.service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.stereotype.Service;
import com.example.capstone.note.repository.NoteExportRow;
import com.example.capstone.note.repository.NoteRepository;
import com.example.capstone.topic.domain.Topic;
import com.example.capstone.topic.repository.TopicRepository;

/**
 * 노트를 주제 폴더 구조의 Markdown zip으로 내보낸다. 경로는 노트 정보(본문 없음)만으로 먼저 정하고,
 * 본문은 노트 하나씩 읽어 바로 써서 계정의 노트 전체를 메모리에 올리지 않는다. 아무것도 저장하지 않는다.
 * 호출자는 응답 헤더를 쓰기 전에 {@link #plan}으로 경로를 정한다. 그래서 경로를 정하다 난 오류는 보통 오류 응답이 된다.
 * 주제가 아주 깊으면 폴더 경로가 {@link #MAX_DIR_BYTES}를 넘는 곳부터는 더 깊이 들어가지 않고 그 폴더에 함께 둔다.
 * zip 항목 이름의 한도(65,535바이트)와 압축 해제 도구의 경로 한도를 넘지 않게 하려는 것이다.
 */
@Service
public class NoteExportService {
    private static final String EXTENSION = ".md";
    /** 폴더 경로(끝의 '/' 포함)의 UTF-8 바이트 상한. 파일 이름(제목 200자 이하)을 더해도 항목 이름이 4,000바이트 안이다. */
    static final int MAX_DIR_BYTES = 3_000;
    private final NoteRepository notes;
    private final TopicRepository topics;

    public NoteExportService(NoteRepository notes, TopicRepository topics) {
        this.notes = notes;
        this.topics = topics;
    }

    /** 노트 하나가 놓일 zip 항목. */
    public record Planned(String path, NoteExportRow note) { }

    /** zip에 쓰는 한 항목의 받는 쪽. 항목마다 본문을 읽은 직후 한 번씩 불린다. */
    @FunctionalInterface
    public interface EntrySink {
        void accept(String path, Instant modifiedAt, String body) throws IOException;
    }

    /** 정해 둔 경로대로 zip을 쓴다. 도중에 실패하면 예외를 그대로 던지고 zip을 마무리하지 않는다(잘린 묶음을 온전한 것처럼 끝내지 않는다). */
    public void writeZip(UUID userId, List<Planned> plan, OutputStream out) throws IOException {
        ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8);
        export(userId, plan, (path, modifiedAt, body) -> {
            ZipEntry entry = new ZipEntry(path);
            entry.setLastModifiedTime(FileTime.from(modifiedAt));
            zip.putNextEntry(entry);
            zip.write(body.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        });
        zip.finish();
        zip.flush();
    }

    public void export(UUID userId, boolean includeLinked, EntrySink sink) throws IOException {
        export(userId, plan(userId, includeLinked), sink);
    }

    public void export(UUID userId, List<Planned> plan, EntrySink sink) throws IOException {
        for (Planned planned : plan) {
            Optional<String> body = notes.bodyOf(userId, planned.note().id());
            // 계획한 뒤에 지워진 노트는 건너뛴다.
            if (body.isPresent()) { sink.accept(planned.path(), planned.note().updatedAt(), body.get()); }
        }
    }

    /** 항목 경로와 순서를 정한다. 미분류 노트가 맨 위, 이어서 주제 순서대로 폴더 안을 채운다. */
    public List<Planned> plan(UUID userId, boolean includeLinked) {
        List<NoteExportRow> rows = new ArrayList<>(notes.exportRows(userId, includeLinked));
        rows.sort(Comparator.comparing(NoteExportRow::title).thenComparing(NoteExportRow::id));
        Map<UUID, List<NoteExportRow>> notesByTopic = new HashMap<>();
        for (NoteExportRow row : rows) { notesByTopic.computeIfAbsent(row.topicId(), k -> new ArrayList<>()).add(row); }
        Map<UUID, List<Topic>> children = new HashMap<>();
        for (Topic topic : topics.findByUserId(userId)) { children.computeIfAbsent(topic.getParentId(), k -> new ArrayList<>()).add(topic); }
        Comparator<Topic> order = Comparator.comparingInt(Topic::getSortOrder).thenComparing(Topic::getName).thenComparing(Topic::getId);
        children.values().forEach(list -> list.sort(order));

        List<Planned> plan = new ArrayList<>(rows.size());
        Set<UUID> placed = new HashSet<>();
        ExportNames.Folder root = new ExportNames.Folder();
        fill("", null, root, notesByTopic, children, plan, placed, new HashSet<>());
        // 어느 주제에도 닿지 않는 노트가 있으면 맨 위에 둔다. 내보내기에서 노트가 빠지지 않게 하는 안전망이다.
        for (NoteExportRow row : rows) {
            if (!placed.contains(row.id())) { plan.add(new Planned(root.claim(ExportNames.clean(row.title()), EXTENSION), row)); }
        }
        return plan;
    }

    private void fill(String dir, UUID topicId, ExportNames.Folder folder, Map<UUID, List<NoteExportRow>> notesByTopic,
            Map<UUID, List<Topic>> children, List<Planned> plan, Set<UUID> placed, Set<UUID> visited) {
        // 한 폴더 안에서 하위 폴더 이름을 먼저 정한 뒤 노트 파일 이름을 정한다. 폴더와 파일은 같은 이름 공간이다.
        List<Topic> subTopics = children.getOrDefault(topicId, List.of());
        Map<UUID, String> subDirs = new HashMap<>();
        for (Topic child : subTopics) { subDirs.put(child.getId(), folder.claim(ExportNames.clean(child.getName()), "")); }
        for (NoteExportRow row : notesByTopic.getOrDefault(topicId, List.of())) {
            plan.add(new Planned(dir + folder.claim(ExportNames.clean(row.title()), EXTENSION), row));
            placed.add(row.id());
        }
        for (Topic child : subTopics) {
            if (!visited.add(child.getId())) continue;
            String childDir = dir + subDirs.get(child.getId()) + "/";
            if (childDir.getBytes(StandardCharsets.UTF_8).length > MAX_DIR_BYTES) {
                // 너무 깊은 주제는 지금 폴더에 함께 둔다. 같은 이름 공간(folder)에서 이름을 받으므로 겹치지 않는다.
                fill(dir, child.getId(), folder, notesByTopic, children, plan, placed, visited);
            } else {
                fill(childDir, child.getId(), new ExportNames.Folder(), notesByTopic, children, plan, placed, visited);
            }
        }
    }
}
