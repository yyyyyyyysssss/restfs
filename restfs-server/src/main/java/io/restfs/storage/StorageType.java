package io.restfs.storage;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.Locale;

public enum StorageType {
    LOCAL(MultipartStrategy.FILESYSTEM),
    S3(MultipartStrategy.NATIVE),
    SMB(MultipartStrategy.POSITIONAL),
    SFTP(MultipartStrategy.FILESYSTEM),
    WEBDAV(MultipartStrategy.FILESYSTEM);

    private final MultipartStrategy multipartStrategy;

    StorageType(MultipartStrategy multipartStrategy) {
        this.multipartStrategy = multipartStrategy;
    }

    public MultipartStrategy multipartStrategy() {
        return multipartStrategy;
    }

    @JsonCreator
    public static StorageType parse(String value) {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
