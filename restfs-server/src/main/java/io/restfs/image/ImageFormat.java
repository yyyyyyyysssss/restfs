package io.restfs.image;

import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;

import java.awt.image.BufferedImage;
import java.util.Locale;

public enum ImageFormat {
    JPEG("jpg", "image/jpeg", BufferedImage.TYPE_INT_RGB),
    PNG("png", "image/png", BufferedImage.TYPE_INT_ARGB),
    GIF("gif", "image/gif", BufferedImage.TYPE_INT_ARGB),
    BMP("bmp", "image/bmp", BufferedImage.TYPE_INT_RGB),
    TIFF("tiff", "image/tiff", BufferedImage.TYPE_INT_ARGB),
    WBMP("wbmp", "image/vnd.wap.wbmp", BufferedImage.TYPE_BYTE_BINARY);

    public final String extension;
    public final String contentType;
    final int pixelType;

    ImageFormat(String extension, String contentType, int pixelType) {
        this.extension = extension;
        this.contentType = contentType;
        this.pixelType = pixelType;
    }

    private static ImageFormat lookup(String name) {
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "JPEG", "JPG" -> JPEG;
            case "PNG" -> PNG;
            case "GIF" -> GIF;
            case "BMP" -> BMP;
            case "TIFF", "TIF" -> TIFF;
            case "WBMP" -> WBMP;
            default -> null;
        };
    }

    public static ImageFormat parse(String value) {
        if (value == null) return null;
        var format = lookup(value);
        if (format == null) throw ApiException.invalid("Expected format=jpeg, png, gif, bmp, tiff or wbmp");
        return format;
    }

    static ImageFormat detected(String name) {
        var format = lookup(name);
        if (format == null) throw new ApiException(ErrorCode.UNSUPPORTED_IMAGE, "Unsupported image format");
        return format;
    }
}
