package com.example.capstone.note.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;
import com.example.capstone.note.domain.Note;

public record NoteResponse(
        @Schema(description = "노트 UUID", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID id,
        @Schema(description = "주제 UUID. null이면 미분류이며 이 필드는 항상 응답에 포함됩니다.", types = {"string", "null"}, requiredMode = Schema.RequiredMode.REQUIRED)
        UUID topicId,
        @Schema(description = "정규화된 노트 제목", requiredMode = Schema.RequiredMode.REQUIRED, example = "트랜잭션")
        String title,
        @Schema(description = "편집용 전체 원문. Markdown·HTML 여부와 관계없이 입력 원문입니다.", requiredMode = Schema.RequiredMode.REQUIRED, example = "트랜잭션은 여러 작업을 하나의 단위로 처리합니다.")
        String body,
        @Schema(description = "낙관적 잠금 버전. 다음 저장 요청에 그대로 사용하세요.", requiredMode = Schema.RequiredMode.REQUIRED, example = "0")
        int version,
        @Schema(description = "생성 시각 (RFC 3339 UTC)", requiredMode = Schema.RequiredMode.REQUIRED, example = "2026-10-02T00:00:00Z")
        Instant createdAt,
        @Schema(description = "최근 수정 시각 (RFC 3339 UTC)", requiredMode = Schema.RequiredMode.REQUIRED, example = "2026-10-02T00:00:00Z")
        Instant updatedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "출처. 연결한 폴더에서 온 노트에만 folder로 옵니다. 없으면 직접 쓴 노트(manual)입니다.", allowableValues = {"manual", "folder"}, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String source,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "이 노트가 온 연결. 연결이 살아 있는 연결된 노트에만 옵니다. 연결을 끊고 남긴 노트에는 없습니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        UUID linkId,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "연결한 폴더를 기준으로 한 파일의 상대 경로. 연결된 노트에만 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String externalPath,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "마지막 동기화 때 그 파일의 수정 시각 (RFC 3339 UTC). 연결된 노트에만 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Instant externalModifiedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "연결된 노트에만 true로 옵니다. 제목·본문 수정과 주제 이동은 409 NOTE_READ_ONLY입니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Boolean readOnly,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "마지막으로 끝낸 동기화에서 바깥 파일이 보이지 않은 노트에만 true로 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Boolean externalMissing,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "예시 노트 넣기로 들어온 노트에만 true로 옵니다. 그 밖의 노트에는 필드가 없습니다. 고쳐도 남습니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Boolean example) {
    public static NoteResponse from(Note note) {
        boolean linked=note.isReadOnly();
        return new NoteResponse(note.getId(),note.getTopicId(),note.getTitle(),note.getBody(),note.getVersion(),note.getCreatedAt(),note.getUpdatedAt(),
                linked?Note.SOURCE_FOLDER:null,linked?note.getLinkId():null,linked?note.getExternalPath():null,linked?note.getExternalModifiedAt():null,
                linked?Boolean.TRUE:null,linked && note.isExternalMissing()?Boolean.TRUE:null,
                note.getExampleSet()==null?null:Boolean.TRUE);
    }
}
