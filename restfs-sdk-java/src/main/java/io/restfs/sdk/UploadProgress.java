package io.restfs.sdk;

public record UploadProgress(UploadPhase phase, long uploadedBytes, long confirmedBytes, long totalBytes,
        int completedParts, int totalParts, double percent, double speed) {  }
