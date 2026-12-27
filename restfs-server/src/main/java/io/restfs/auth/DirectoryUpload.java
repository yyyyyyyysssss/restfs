package io.restfs.auth;

import io.restfs.support.JobLog;
import io.restfs.api.ApiException;
import io.restfs.storage.StorageException;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Sequential, resumable browser writes. Only a verified complete file reaches the provider. */
@Component
final class DirectoryUpload {
    private final Path root;
    private final Set<Path> active = ConcurrentHashMap.newKeySet();

    DirectoryUpload(@Value("${file.root}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize().resolve(".direct");
    }

    long append(String id, String bucket, String path, String checksum, long offset, long size, long total,
                InputStream data, Consumer<InputStream> publish) {
        if (checksum == null || !checksum.matches("[0-9a-f]{64}") || offset < 0 || size <= 0 || offset > total - size)
            throw ApiException.invalid("Invalid directory upload part");
        String key = DigestUtils.sha256Hex(id + "/" + bucket + "/" + total + "/" + checksum + "/" + path);
        Path file = root.resolve(key + ".part");
        if (!active.add(file)) throw ApiException.conflict("Part is busy");
        try {
            if (Files.isSymbolicLink(root) || Files.isSymbolicLink(file)) throw new IOException("Invalid staging path");
            Files.createDirectories(root);
            long next = Files.exists(file) ? Files.size(file) : 0;
            if (next < total) {
                if (offset != next) return next;
                try (var out = Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                        LinkOption.NOFOLLOW_LINKS)) {
                    if (data.transferTo(out) != size) throw new IOException("Incomplete part");
                }
                if (offset + size < total) return offset + size;
            }
            boolean valid;
            try (var in = Files.newInputStream(file)) {
                valid = Files.size(file) == total && DigestUtils.sha256Hex(in).equals(checksum);
            }
            if (!valid) {
                Files.deleteIfExists(file);
                throw ApiException.invalid("File checksum mismatch");
            }
            try (var in = Files.newInputStream(file)) { publish.accept(in); }
            Files.deleteIfExists(file);
            return total;
        } catch (IOException e) { throw new StorageException(e); }
        finally { active.remove(file); }
    }

    Path beginDavUpload() throws IOException {
        if (Files.isSymbolicLink(root)) throw new IOException("Invalid staging directory");
        Files.createDirectories(root);
        Path part = Files.createTempFile(root, "dav-", ".part");
        active.add(part);
        return part;
    }

    void endDavUpload(Path part) throws IOException {
        try { Files.deleteIfExists(part); }
        finally { active.remove(part); }
    }

    @Scheduled(fixedDelay = 3600000)
    void cleanup() throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var job = new JobLog("staging.cleanup")) {
            try { cleanup(job); }
            catch (IOException | RuntimeException ex) { job.failure(ex, true); }
        }
    }

    private void cleanup(JobLog job) throws IOException {
        var cutoff = Instant.now().minus(24, ChronoUnit.HOURS);
        try (var parts = Files.newDirectoryStream(root, "*.part")) {
            for (Path part : parts) {
                if (!active.add(part)) continue;
                try {
                    if (Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(part).toInstant().isBefore(cutoff)
                            && Files.deleteIfExists(part)) job.processed(1);
                } finally { active.remove(part); }
            }
        }
    }
}
