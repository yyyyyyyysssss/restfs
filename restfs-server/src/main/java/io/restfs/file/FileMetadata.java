package io.restfs.file;

import java.time.Instant;
import java.time.ZoneOffset;

public record FileMetadata(String id, String bucket, String storageId, String filename, String contentType,
                           long size, String etag, ChecksumAlgorithm checksumAlgorithm, String checksum,
                           Instant createdAt, FileVisibility visibility, String contentUrl) {
    public static FileMetadata from(FileObject file, FileService files) {
        return new FileMetadata(file.getFileId(), file.getBucketName(), file.getStorageId(),
                file.getOriginalName(), file.getContentType(), file.getFileSize(), file.getEtag(),
                file.getChecksumAlgorithm(), file.getChecksum(), file.getCreatedAt().toInstant(ZoneOffset.UTC),
                file.getVisibility(), files.url("files/" + file.getFileId() + "/content"));
    }
}
