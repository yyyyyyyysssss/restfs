package io.restfs.sdk;

import java.util.List;

public record UploadCapabilities(String defaultStorageId, FileVisibility defaultVisibility, long maxFileSize, long maxSimpleUploadSize, int maxPartSize,
                                 int maxParts, List<Backend> storages) {
    public record Backend(String storageId, int minPartSize) {}
}
