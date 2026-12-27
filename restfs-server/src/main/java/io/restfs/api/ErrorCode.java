package io.restfs.api;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    QUOTA_EXCEEDED(HttpStatus.INSUFFICIENT_STORAGE),
    DISK_FULL(HttpStatus.INSUFFICIENT_STORAGE),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    REQUEST_TIMEOUT(HttpStatus.SERVICE_UNAVAILABLE),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED),
    FORBIDDEN(HttpStatus.FORBIDDEN),
    UNSUPPORTED_IMAGE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    INVALID_REQUEST(HttpStatus.BAD_REQUEST),
    INVALID_SIGNATURE(HttpStatus.FORBIDDEN),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    CHECKSUM_MISMATCH(HttpStatus.CONFLICT),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT),
    PART_WRITE_IN_PROGRESS(HttpStatus.CONFLICT),
    UPLOAD_IN_PROGRESS(HttpStatus.CONFLICT),
    CONFLICT(HttpStatus.CONFLICT),
    UPLOAD_LIMIT(HttpStatus.CONTENT_TOO_LARGE),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR),
    BACKEND_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
