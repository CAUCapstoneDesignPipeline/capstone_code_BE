package com.example.capstone.note.repository;

import java.time.Instant;
import java.util.UUID;

/** 내보내기가 경로를 정하는 데 쓰는 노트 정보. 본문은 담지 않는다. */
public record NoteExportRow(UUID id, UUID topicId, String title, Instant updatedAt) { }
