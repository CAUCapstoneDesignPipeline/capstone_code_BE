package com.example.capstone.global.exception;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED),
    FORBIDDEN(HttpStatus.FORBIDDEN),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    TOPIC_NAME_TAKEN(HttpStatus.CONFLICT),
    TOPIC_ORDER_CONFLICT(HttpStatus.CONFLICT),
    NOTE_TITLE_TAKEN(HttpStatus.CONFLICT),
    NOTE_DELETE_BLOCKED(HttpStatus.CONFLICT),
    NOTE_CONFLICT(HttpStatus.CONFLICT),
    NOTE_READ_ONLY(HttpStatus.CONFLICT),
    NOTE_LINK_SYNC_CONFLICT(HttpStatus.CONFLICT),
    NOTE_LINK_LIMIT_EXCEEDED(HttpStatus.CONFLICT),
    REVIEW_CONFLICT(HttpStatus.CONFLICT),
    RECOMMENDATION_STALE(HttpStatus.CONFLICT),
    CANDIDATE_CLOSED(HttpStatus.CONFLICT),
    AI_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    UPLOAD_LIMIT_EXCEEDED(HttpStatus.PAYLOAD_TOO_LARGE),
    CHAT_INPUT_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE),
    UNSUPPORTED_FILE_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    CONVERSION_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    CONVERSION_CONFLICT(HttpStatus.CONFLICT),
    CONVERSION_PAGE_LIMIT_EXCEEDED(HttpStatus.CONFLICT),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
