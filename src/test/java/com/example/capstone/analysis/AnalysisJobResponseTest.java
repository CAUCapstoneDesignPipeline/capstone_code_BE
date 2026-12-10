package com.example.capstone.analysis;

import java.util.List;
import org.junit.jupiter.api.Test;
import com.example.capstone.analysis.dto.response.AnalysisJobResponse;
import static org.junit.jupiter.api.Assertions.*;

class AnalysisJobResponseTest {
    @Test void errorMessageIsOnlyForFailedJobsWithAFailureCode() {
        for (String status : List.of("pending", "running", "succeeded")) assertNull(AnalysisJobResponse.errorMessage(status, "TIMEOUT"), status);
        assertNull(AnalysisJobResponse.errorMessage("failed", null), "failureCode가 없는 옛 작업");
        assertNull(AnalysisJobResponse.errorMessage("failed", " "));
    }
    @Test void everyKnownFailureCodeHasAFixedSentenceAndUnknownCodesGetAGenericOne() {
        for (String code : List.of("TIMEOUT", "UNAVAILABLE", "INVALID_RESPONSE", "INPUT_LIMIT", "PROFILE", "CONFIGURATION", "AUTHENTICATION",
                "INTERNAL", "CANCELLED", "STALE_INPUT", "LEGACY_WORK_NOT_RESUMABLE")) {
            String message = AnalysisJobResponse.errorMessage("failed", code);
            assertNotNull(message, code); assertFalse(message.contains(code), code);
            assertNotEquals(AnalysisJobResponse.errorMessage("failed", "SOMETHING_NEW"), message, code);
        }
        assertEquals("분석하지 못했습니다. 잠시 뒤 다시 시도해 주세요.", AnalysisJobResponse.errorMessage("failed", "SOMETHING_NEW"));
    }
    @Test void continuingJobDropsTheFailureMessage() {
        var failed = new AnalysisJobResponse(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), 1, "failed", java.time.Instant.EPOCH, null, java.time.Instant.EPOCH,
                "superseded", 1L, "STALE_INPUT");
        assertNotNull(failed.errorMessage());
        var continuing = failed.continuing();
        assertEquals("pending", continuing.status()); assertNull(continuing.failureCode()); assertNull(continuing.errorMessage());
    }
}
