package io.restfs.sdk;

public record FileMetadata(String id, String bucket, String storageId, String filename,
        String contentType, long size, String etag, String checksumAlgorithm,
        String checksum, String createdAt, FileVisibility visibility, String contentUrl) {  }
