package io.restfs.image;

import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import io.restfs.storage.ObjectKey;
import io.restfs.storage.StorageException;
import io.restfs.storage.StorageProvider;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class Images {
    private static final int HEADER_LIMIT = 512 * 1024;
    private static final long MAX_BYTES = 32L * 1024 * 1024;
    private static final long MAX_PIXELS = 40_000_000L;

    private Images() {}

    public static boolean candidate(String type) {
        return type.regionMatches(true, 0, "image/", 0, 6)
                || type.regionMatches(true, 0, "application/octet-stream", 0, 24);
    }

    static ImageFormat defaultFormat(StorageProvider storage, ObjectKey key, long length) {
        if (length > MAX_BYTES) throw limit();
        if (length == 0) throw unsupported();
        // ImageIO detects the container from its signature, regardless of the upload's MIME type.
        return read(storage, key, Math.min(length, 64), (reader, orientation) -> {
            var format = ImageFormat.detected(reader.getFormatName());
            return format == ImageFormat.GIF ? ImageFormat.PNG : format;
        }, false);
    }

    static byte[] thumbnail(StorageProvider storage, ObjectKey key, long length, ThumbnailSize size,
                            ImageFormat format) {
        if (length > MAX_BYTES) throw limit();
        if (length == 0) throw unsupported();
        return read(storage, key, length, (reader, orientation) -> {
            int w = reader.getWidth(0), h = reader.getHeight(0);
            int edge = Math.max(w, h);
            if (w <= 0 || h <= 0 || edge > 32768 || (long) w * h > MAX_PIXELS) throw limit();
            var params = reader.getDefaultReadParam();
            int sample = Math.max(1, edge / (size.edge * 2));
            params.setSourceSubsampling(sample, sample, 0, 0);
            BufferedImage source = reader.read(0, params);
            double scale = Math.min(1, (double) size.edge / edge);
            int width = Math.max(1, (int) Math.round(w * scale));
            int height = Math.max(1, (int) Math.round(h * scale));
            var result = new BufferedImage(orientation >= 5 ? height : width,
                    orientation >= 5 ? width : height, format.pixelType);
            var graphics = result.createGraphics();
            try {
                if (!result.getColorModel().hasAlpha()) {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0, 0, result.getWidth(), result.getHeight());
                }
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                graphics.transform(transform(orientation, width, height));
                graphics.drawImage(source, 0, 0, width, height, null);
            } finally {
                graphics.dispose();
            }
            var output = new ByteArrayOutputStream();
            if (!ImageIO.write(result, format.name(), output)) {
                throw new ApiException(ErrorCode.INTERNAL_ERROR, "Image writer unavailable");
            }
            return output.toByteArray();
        });
    }

    private interface Decode<T> {
        T apply(ImageReader reader, int orientation) throws IOException;
    }

    private static <T> T read(StorageProvider storage, ObjectKey key, long length, Decode<T> decode) {
        return read(storage, key, length, decode, true);
    }

    private static <T> T read(StorageProvider storage, ObjectKey key, long length, Decode<T> decode,
                              boolean fullImage) {
        try (var input = fullImage ? storage.openSequential(key, length) : storage.open(key, 0, length);
             var stream = new MemoryCacheImageInputStream(new BufferedInputStream(input, 8192))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw unsupported();
            var reader = readers.next();
            try {
                var format = ImageFormat.detected(reader.getFormatName());
                int orientation = fullImage && format == ImageFormat.JPEG ? orientation(stream) : 1;
                stream.seek(0);
                reader.setInput(stream, true, true);
                return decode.apply(reader, orientation);
            } finally {
                reader.dispose();
            }
        } catch (ApiException | StorageException ex) {
            throw ex;
        } catch (IOException | RuntimeException invalid) {
            throw unsupported();
        }
    }

    private static ApiException unsupported() {
        return new ApiException(ErrorCode.UNSUPPORTED_IMAGE, "Unreadable or unsupported image");
    }

    private static ApiException limit() {
        return new ApiException(ErrorCode.UPLOAD_LIMIT, "Image exceeds thumbnail processing limits");
    }

    // Look only at JPEG APP1 / TIFF IFD0. Ignore malformed or unrelated optional metadata.
    private static int orientation(ImageInputStream in) throws IOException {
        in.seek(2);
        while (in.getStreamPosition() < HEADER_LIMIT && in.read() == 0xff) {
            int marker = in.read();
            if (marker == 0xda || marker == 0xd9 || marker < 0) break;
            int length = in.readUnsignedShort() - 2;
            if (length < 0 || in.getStreamPosition() + length > HEADER_LIMIT) break;
            if (marker != 0xe1 || length < 16) {
                in.skipBytes(length);
                continue;
            }
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            ByteBuffer app = ByteBuffer.wrap(bytes);
            if (app.getInt() != 0x45786966 || app.getShort() != 0) continue;
            var tiff = app.slice();
            int order = tiff.getShort();
            if (order == 0x4949) tiff.order(ByteOrder.LITTLE_ENDIAN);
            else if (order != 0x4d4d) continue;
            if (tiff.getShort() != 42) continue;
            int offset = tiff.getInt();
            if (offset < 8 || offset > tiff.limit() - 2) continue;
            int count = Short.toUnsignedInt(tiff.getShort(offset));
            for (int i = 0, pos = offset + 2; i < count && pos <= tiff.limit() - 12; i++, pos += 12) {
                if (tiff.getShort(pos) == 0x112 && tiff.getShort(pos + 2) == 3 && tiff.getInt(pos + 4) == 1) {
                    int value = tiff.getShort(pos + 8);
                    if (value >= 1 && value <= 8) return value;
                }
            }
        }
        return 1;
    }

    private static AffineTransform transform(int orientation, int w, int h) {
        return switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, w, h);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, h);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, h, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, h, w);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, w);
            default -> new AffineTransform();
        };
    }
}
