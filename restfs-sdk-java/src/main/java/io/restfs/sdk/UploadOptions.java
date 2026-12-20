package io.restfs.sdk;

public record UploadOptions(String filename,
        String contentType,
        String bucket,
        String storageId,
        FileVisibility visibility,
        boolean deduplicate,
        String idempotencyKey,
        java.util.function.Consumer<UploadProgress> onProgress) {
    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private String filename = null;
        private String contentType = null;
        private String bucket = null;
        private String storageId = null;
        private FileVisibility visibility;
        private boolean deduplicate = false;
        private String idempotencyKey = null;
        private java.util.function.Consumer<UploadProgress> onProgress = p -> {};

        public Builder filename(String value) { filename = value; return this; }
        public Builder contentType(String value) { contentType = value; return this; }
        public Builder bucket(String value) { bucket = value; return this; }
        public Builder storageId(String value) { storageId = value; return this; }
        public Builder visibility(FileVisibility value) { visibility = value; return this; }
        public Builder deduplicate(boolean value) { deduplicate = value; return this; }
        public Builder idempotencyKey(String value) { idempotencyKey = value; return this; }
        public Builder onProgress(java.util.function.Consumer<UploadProgress> value) { onProgress = value; return this; }

        public UploadOptions build() {
            return new UploadOptions(filename, contentType, bucket, storageId, visibility, deduplicate, idempotencyKey, onProgress);
        }
    }
}
