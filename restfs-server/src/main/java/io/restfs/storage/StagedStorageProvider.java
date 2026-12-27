package io.restfs.storage;

import java.io.*;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.util.*;
import java.util.function.Supplier;
import org.apache.commons.codec.digest.DigestUtils;

/** Remote targets receive a single sequential upload. Only the parts live on the shared volume. */
abstract class StagedStorageProvider implements StorageProvider {
    private final LocalStorageProvider staging;

    StagedStorageProvider(Path root) {
        staging = new LocalStorageProvider(root.toString());
    }

    final void probeStaging() {
        staging.probe();
    }

    @Override
    public String initiate(ObjectKey key, String contentType) {
        return "fs:" + staging.initiate(key, contentType);
    }

    @Override
    public String writePart(ObjectKey key, String id, int number, long offset, Supplier<InputStream> data, long size) {
        return staging.writeStagedPart(key, data, size);
    }

    @Override
    public Optional<String> complete(ObjectKey key, String id, List<Part> parts, String contentType) {
        long size = parts.stream().mapToLong(Part::size).sum();
        var digest = DigestUtils.getSha256Digest();
        upload(key, contentType, () -> {
            digest.reset();
            return new DigestInputStream(new PartStream(key, parts.iterator()), digest);
        }, size);
        return Optional.of(HexFormat.of().formatHex(digest.digest()));
    }

    @Override
    public void afterComplete(ObjectKey key, String id) {
        abort(key, id);
    }

    @Override
    public void abort(ObjectKey key, String id) {
        staging.abort(key, id);
    }

    // Open at most one file, including when an upload is interrupted and the stream is closed.
    private final class PartStream extends InputStream {
        private final ObjectKey key;
        private final Iterator<Part> parts;
        private InputStream current;

        PartStream(ObjectKey key, Iterator<Part> parts) {
            this.key = key;
            this.parts = parts;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            while (true) {
                if (current == null) {
                    if (!parts.hasNext()) return -1;
                    current = staging.openPart(key, parts.next());
                }
                int n = current.read(buffer, offset, length);
                if (n >= 0) return n;
                current.close();
                current = null;
            }
        }

        @Override public void close() throws IOException {
            if (current != null) current.close();
        }
    }
}
