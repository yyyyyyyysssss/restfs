package io.restfs.sdk;

public record UploadGrant(String token, String grantId, String endpoint, String bucket, String storageId,
        UploadMode mode, long maxSize, String expiresAt, String uploadId) { @Override public String toString() { return "UploadGrant[grantId=" + grantId + "]"; } }
