package io.restfs.sdk;

public record UploadSession(String uploadId, String bucket, String storageId, String status,
        int totalParts, long totalSize, long uploadedBytes, java.util.List<Integer> uploadedParts,
        FileMetadata file, String expiresAt, int partSize, String filename, String contentType,
        String checksum, String errorCode) {  }
