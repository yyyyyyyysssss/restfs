package io.restfs.sdk;

public record UploadCheckpoint(String uploadId, long size, String fingerprint) {  }
