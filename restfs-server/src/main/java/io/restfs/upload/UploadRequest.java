package io.restfs.upload;

import io.restfs.file.FileVisibility;
import jakarta.validation.constraints.*;

public record UploadRequest(
        @NotBlank @Size(max = 512) String filename,
        @Size(max = 255) String contentType,
        @NotNull @Positive Long totalSize,
        @NotNull @Positive Integer partSize,
        @Null String bucket, @Null String storageId,
        @Pattern(regexp = "[a-f0-9]{64}") String checksum, FileVisibility visibility, String space) {
    public UploadRequest(String filename, String contentType, Long totalSize, Integer partSize,
                         String bucket, String storageId, String checksum, FileVisibility visibility) {
        this(filename, contentType, totalSize, partSize, bucket, storageId, checksum, visibility, null);
    }
    public UploadRequest(String filename, String contentType, Long totalSize, Integer partSize,
                         String bucket, String storageId, String checksum) {
        this(filename, contentType, totalSize, partSize, bucket, storageId, checksum, FileVisibility.PRIVATE);
    }

    public UploadRequest(String filename, String contentType, Long totalSize, Integer partSize,
                         String bucket, String storageId) {
        this(filename, contentType, totalSize, partSize, bucket, storageId, null);
    }
}
