package com.example.capstone.user.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "탈퇴 확인", example = "{\"confirm\":\"계정 삭제\"}")
public record AccountDeletionRequest(
        @Schema(description = "사용자가 확인 창에 직접 입력한 문구. 앞뒤 공백을 지우고 NFC로 맞춘 값이 \"계정 삭제\"와 같아야 합니다.",
                requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 20, example = "계정 삭제") String confirm) {
}
