package com.example.capstone.note.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;
import com.example.capstone.note.domain.Note;

public record NoteSummaryResponse(
        @Schema(description = "노트 UUID. 단건 원문 조회에 사용합니다.", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID id,
        @Schema(description = "주제 UUID 또는 null(미분류). 필드는 항상 포함됩니다.", types = {"string", "null"}, requiredMode = Schema.RequiredMode.REQUIRED)
        UUID topicId,
        @Schema(description = "노트 제목", requiredMode = Schema.RequiredMode.REQUIRED, example = "트랜잭션")
        String title,
        @Schema(description = "최대 80 코드 포인트의 본문 문맥. 전체 body가 아니며 Markdown·HTML을 실행하지 않고 텍스트로 표시합니다.", requiredMode = Schema.RequiredMode.REQUIRED, example = "트랜잭션은 여러 작업을 하나의 단위로 처리합니다.", maxLength = 80)
        String snippet,
        @Schema(description = "목록 조회 시점의 version. 편집기 열기는 단건 조회를 사용하세요.", requiredMode = Schema.RequiredMode.REQUIRED, example = "0")
        int version,
        @Schema(description = "최근 수정 시각 (RFC 3339 UTC)", requiredMode = Schema.RequiredMode.REQUIRED, example = "2026-10-02T00:00:00Z")
        Instant updatedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "출처. 연결한 폴더에서 온 노트에만 folder로 옵니다.", allowableValues = {"manual", "folder"}, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String source,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "이 노트가 온 연결. 연결이 살아 있는 연결된 노트에만 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        UUID linkId,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "연결한 폴더를 기준으로 한 파일의 상대 경로. 연결된 노트에만 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String externalPath,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "연결된 노트에만 true로 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Boolean readOnly,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "바깥 파일이 사라진 것으로 표시된 노트에만 true로 옵니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Boolean externalMissing,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "예시 노트 넣기로 들어온 노트에만 true로 옵니다. 그 밖의 노트에는 필드가 없습니다.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Boolean example) {
    public static NoteSummaryResponse from(Note note,String snippet) {
        boolean linked=note.isReadOnly();
        return new NoteSummaryResponse(note.getId(),note.getTopicId(),note.getTitle(),snippet,note.getVersion(),note.getUpdatedAt(),
                linked?Note.SOURCE_FOLDER:null,linked?note.getLinkId():null,linked?note.getExternalPath():null,
                linked?Boolean.TRUE:null,linked && note.isExternalMissing()?Boolean.TRUE:null,
                note.getExampleSet()==null?null:Boolean.TRUE);
    }
}
