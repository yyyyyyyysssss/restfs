package io.restfs.image;

import io.restfs.api.ApiException;
import io.restfs.storage.ObjectKey;

import java.util.Locale;

public enum ThumbnailSize {
    SMALL(128), MEDIUM(320), LARGE(800);

    final int edge;

    ThumbnailSize(int edge) {
        this.edge = edge;
    }

    public String parameter() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static ThumbnailSize parse(String value) {
        if (value == null) return null;
        for (var size : values()) {
            if (size.name().equalsIgnoreCase(value)) return size;
        }
        throw ApiException.invalid("Expected thumbnail=small, medium or large");
    }

    public ObjectKey key(ObjectKey source, ImageFormat format) {
        return new ObjectKey(source.bucket(), source.key() + ".thumb-" + edge + "." + format.extension);
    }
}
