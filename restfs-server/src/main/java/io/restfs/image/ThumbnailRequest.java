package io.restfs.image;

import io.restfs.api.ApiException;

public record ThumbnailRequest(ThumbnailSize size, ImageFormat format) {
    public static ThumbnailRequest parse(String thumbnail, String format) {
        if (thumbnail == null) {
            if (format != null) throw ApiException.invalid("format requires thumbnail");
            return null;
        }
        return new ThumbnailRequest(ThumbnailSize.parse(thumbnail), ImageFormat.parse(format));
    }

    public String scope() {
        return size.name() + (format == null ? "" : "-" + format.name());
    }

    public String query() {
        return "?thumbnail=" + size.parameter() + (format == null ? "" : "&format=" + format.extension);
    }
}
