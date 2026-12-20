package io.restfs.storage;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.Locale;

public enum StorageType {
    LOCAL, S3, SFTP, WEBDAV;

    @JsonCreator
    public static StorageType parse(String value) {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
