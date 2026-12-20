package io.restfs.upload;

public enum UploadStatus {
    PENDING, UPLOADING, MERGING, RECOVERING, COMPLETED,
    ABORTING, ABORTED, EXPIRING, EXPIRED, FAILED
}
