package io.restfs.storage;

import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.function.Supplier;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class StagedStorageTests {
    private final ObjectKey key = new ObjectKey("docs", "a".repeat(32) + ".mp4");

    // Exercise the actual SFTP routing but replace the final network transfer.
    private static final class Target extends SftpStorageProvider {
        int attempts;
        Target(Path root) {
            super("example.org", 22, "test", "test", "SHA256:" + "A".repeat(43), "/", 1, 1, 0, root);
        }

        @Override public String upload(ObjectKey key, String type, Supplier<InputStream> data, long size) {
            assertEquals("video/mp4", type);
            assertEquals(5, size);
            try (var in = data.get()) {
                if (++attempts == 1) {
                    assertEquals('a', in.read());
                    throw new StorageException("interrupted");
                }
                var out = new ByteArrayOutputStream();
                assertEquals(size, in.transferTo(out));
                assertEquals("abcde", out.toString(UTF_8));
                return key.key();
            } catch (IOException e) { throw new StorageException(e); }
        }
    }

    @Test void sharedDirectoryAndInterruptedMerge(@TempDir Path root) throws IOException {
        try (var a = new Target(root); var b = new Target(root)) {
            var id = a.initiate(key, "video/mp4");
            var tail = b.writePart(key, id, 2, 3, () -> new ByteArrayInputStream("de".getBytes(UTF_8)), 2);
            var head = a.writePart(key, id, 1, 0, () -> new ByteArrayInputStream("abc".getBytes(UTF_8)), 3);
            // A stale writer finishing late cannot replace the committed receipt.
            b.writePart(key, id, 1, 0, () -> new ByteArrayInputStream("xxx".getBytes(UTF_8)), 3);
            var parts = List.of(new StorageProvider.Part(1, head, 3), new StorageProvider.Part(2, tail, 2));
            var managed = new ManagedStorage(b);
            assertThrows(StorageException.class, () -> managed.complete(key, id, parts, "video/mp4"));
            assertEquals(DigestUtils.sha256Hex("abcde"), managed.complete(key, id, parts, "video/mp4").orElseThrow());
            assertEquals(2, b.attempts);
            a.afterComplete(key, id);
            try (var files = Files.walk(root)) { assertFalse(files.anyMatch(Files::isRegularFile)); }
        }
    }

    @Test void cancelWithoutRemoteConnection(@TempDir Path root) throws IOException {
        try (var target = new Target(root)) {
            var id = target.initiate(key, "video/mp4");
            target.writePart(key, id, 1, 0, () -> new ByteArrayInputStream(new byte[4]), 4);
            target.abort(key, id);
            target.abort(key, id);
            assertEquals(0, target.attempts);
            try (var files = Files.walk(root)) { assertFalse(files.anyMatch(Files::isRegularFile)); }
        }
    }
}
