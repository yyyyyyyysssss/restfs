package io.restfs.sdk;

public record GrantOptions(String subject,
        String grantId,
        String uploadId,
        String bucket,
        String storageId,
        UploadMode mode,
        long maxSize,
        String contentType,
        java.time.Duration expiresIn) {
    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private String subject = null;
        private String grantId = null;
        private String uploadId = null;
        private String bucket = null;
        private String storageId = null;
        private UploadMode mode = null;
        private long maxSize = 0;
        private String contentType = null;
        private java.time.Duration expiresIn = java.time.Duration.ofMinutes(30);

        public Builder subject(String value) { subject = value; return this; }
        public Builder grantId(String value) { grantId = value; return this; }
        public Builder uploadId(String value) { uploadId = value; return this; }
        public Builder bucket(String value) { bucket = value; return this; }
        public Builder storageId(String value) { storageId = value; return this; }
        public Builder mode(UploadMode value) { mode = value; return this; }
        public Builder maxSize(long value) { maxSize = value; return this; }
        public Builder contentType(String value) { contentType = value; return this; }
        public Builder expiresIn(java.time.Duration value) { expiresIn = value; return this; }

        public GrantOptions build() {
            return new GrantOptions(subject, grantId, uploadId, bucket, storageId, mode, maxSize, contentType, expiresIn);
        }
    }
}
