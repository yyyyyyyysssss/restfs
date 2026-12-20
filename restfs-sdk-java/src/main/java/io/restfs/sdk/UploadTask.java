package io.restfs.sdk;

import org.apache.hc.core5.http.ContentType;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class UploadTask {
    private final RestFsClient client;
    private final Path path;
    private final UploadOptions options;
    private final CompletableFuture<FileMetadata> result = new CompletableFuture<>();
    private final long started = System.nanoTime();
    private volatile Consumer<UploadProgress> listener;
    private volatile UploadCheckpoint checkpoint;
    private volatile boolean canceled;
    private boolean paused;
    private long size, confirmed, initial, lastEvent;
    private int completed, total = 1;

    UploadTask(RestFsClient client, Path path, UploadOptions options, UploadCheckpoint checkpoint) {
        this.client = client;
        this.path = path;
        this.options = options;
        this.listener = options.onProgress();
        this.checkpoint = checkpoint;
    }

    public CompletableFuture<FileMetadata> result() { return result; }
    public UploadCheckpoint checkpoint() { return checkpoint; }
    public void onProgress(Consumer<UploadProgress> callback) { listener = callback; }

    public synchronized void pause() {
        if (!result.isDone()) {
            paused = true;
            emit(UploadPhase.PAUSED);
        }
    }

    public synchronized void resume() {
        paused = false;
        notifyAll();
    }

    public void cancel() {
        if (result.isDone()) return;
        canceled = true;
        resume();
        var cp = checkpoint;
        if (cp != null) {
            for (int attempt = 0; ; attempt++) {
                try {
                    client.cancel(cp.uploadId());
                    break;
                } catch (RestFsException e) {
                    if (e.statusCode() != 409 || !"Part write in progress".equals(e.getMessage()) || attempt >= 4)
                        throw e;
                    RestFsHttpClient.sleep(100L << attempt);
                }
            }
        }
    }

    private synchronized void ready() {
        while (paused && !canceled) {
            try { wait(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException(); }
        }
        if (canceled || result.isCancelled() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private synchronized void emit(UploadPhase phase) {
        emit(phase, confirmed);
    }

    private synchronized void emit(UploadPhase phase, long sent) {
        long now = System.nanoTime();
        if (phase == UploadPhase.UPLOADING && now - lastEvent < 100_000_000) return;
        lastEvent = now;
        double percent = phase == UploadPhase.COMPLETED ? 100 : size == 0 ? 0 : 100.0 * sent / size;
        listener.accept(new UploadProgress(phase, sent, confirmed, size, completed, total, percent,
                (sent - initial) * 1e9 / Math.max(1, now - started)));
    }

    private synchronized void accepted(int count) {
        confirmed += count;
        completed++;
        emit(paused ? UploadPhase.PAUSED : UploadPhase.UPLOADING);
    }

    FileMetadata run() {
        try {
            size = Files.size(path);
            emit(UploadPhase.PREPARING);
            ready();
            var file = transfer();
            confirmed = size;
            completed = total;
            emit(UploadPhase.COMPLETED);
            result.complete(file);
            return file;
        } catch (Exception ex) {
            Throwable failure = ex instanceof CompletionException ? ex.getCause() : ex;
            RuntimeException error = failure instanceof RuntimeException r ? r : new RestFsException(failure);
            if (checkpoint != null && error instanceof RestFsException e && e.uploadId() == null)
                error = new RestFsException(e.statusCode(), e.errorCode(), e.getMessage(), checkpoint.uploadId(), e);
            result.completeExceptionally(error);
            emit(canceled ? UploadPhase.CANCELED : UploadPhase.FAILED);
            throw error;
        } catch (Error fatal) {
            result.completeExceptionally(fatal);
            throw fatal;
        }
    }

    private FileMetadata transfer() throws IOException {
        var caps = client.capabilities();
        var visibility = options.visibility() != null ? options.visibility()
                : caps.defaultVisibility() != null ? caps.defaultVisibility() : FileVisibility.PRIVATE;
        if (size > caps.maxFileSize()) throw new RestFsException("UPLOAD_LIMIT", null);
        String name = options.filename() == null ? path.getFileName().toString() : options.filename();
        String type = options.contentType() == null ? Files.probeContentType(path) : options.contentType();
        if (type == null) type = "application/octet-stream";
        String bucket = options.bucket() == null ? client.bucket : options.bucket();
        String backend = options.storageId() == null ? (client.storage == null ? caps.defaultStorageId() : client.storage) : options.storageId();
        String checksum = null;
        if (options.deduplicate() && checkpoint == null) {
            checksum = hashFile();
            var match = client.check(checksum, size, bucket, backend);
            if (match.found()) {
                var file = client.getFile(match.fileId());
                if (file.visibility() == visibility) return file;
            }
        }
        ready();
        emit(UploadPhase.UPLOADING);
        if (checkpoint == null && size < client.threshold && size <= caps.maxSimpleUploadSize()) {
            var simple = new UploadOptions(name, type, bucket, backend, visibility, false,
                    options.idempotencyKey(), listener);
            return client.simple(() -> {
                try {
                    return new FilterInputStream(Files.newInputStream(path)) {
                        private long sent;
                        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                            ready();
                            int n = super.read(bytes, offset, length);
                            if (n > 0) {
                                sent += n;
                                emit(UploadPhase.UPLOADING, sent);
                            }
                            return n;
                        }
                    };
                }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }, size, simple, true, checksum);
        }
        try (var channel = FileChannel.open(path)) {
            String fingerprint = fingerprint(channel);
            UploadSession session;
            if (checkpoint != null) {
                if (size != checkpoint.size() || !fingerprint.equals(checkpoint.fingerprint()))
                    throw new RestFsException("FILE_CHANGED", checkpoint.uploadId());
                session = client.progress(checkpoint.uploadId());
                if (session.totalSize() != size || !name.equals(session.filename()))
                    throw new RestFsException("FILE_CHANGED", checkpoint.uploadId());
            } else {
                int min = caps.storages().stream().filter(v -> v.storageId().equals(backend))
                        .findFirst().orElseThrow().minPartSize();
                long required = Math.max(min, 1 + (size - 1) / caps.maxParts());
                if (required > caps.maxPartSize()) throw new RestFsException("UPLOAD_LIMIT", null);
                int partSize = (int) Math.min(caps.maxPartSize(), Math.max(client.preferredSize, required));
                var input = RestFsHttpClient.JSON.createObjectNode().put("filename", name).put("totalSize", size)
                        .put("contentType", type).put("partSize", partSize).put("bucket", bucket)
                        .put("storageId", backend).put("visibility", visibility.name())
                        .put("checksum", checksum);
                session = client.http.send("POST", "/uploads", Map.of("Idempotency-Key", RestFsClient.key(options)),
                        () -> RestFsHttpClient.json(input), true, UploadSession.class);
                checkpoint = new UploadCheckpoint(session.uploadId(), size, fingerprint);
                if (canceled) client.cancel(session.uploadId());
            }
            total = session.totalParts();
            confirmed = initial = session.uploadedBytes();
            completed = session.uploadedParts().size();
            if (session.status().equals("UPLOADING") || session.status().equals("PENDING")) {
                sendMissing(session, channel);
                session = client.progress(session.uploadId());
            }
            return awaitMerge(session);
        }
    }

    private void sendMissing(UploadSession session, FileChannel channel) {
        var done = Set.copyOf(session.uploadedParts());
        var next = new AtomicInteger(1);
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        var jobs = new ArrayList<CompletableFuture<Void>>();
        for (int worker = 0; worker < Math.min(client.parallelism, total - done.size()); worker++) {
            jobs.add(CompletableFuture.runAsync(() -> {
                try {
                    for (int n; !stopped.get() && (n = next.getAndIncrement()) <= total;) {
                        if (done.contains(n)) continue;
                        ready();
                        long start = (n - 1L) * session.partSize();
                        byte[] data = read(channel, start, (int) Math.min(size - start, session.partSize()));
                        var headers = Map.of("X-Part-SHA256", HexFormat.of().formatHex(sha().digest(data)));
                        client.http.send("PUT", "/uploads/" + session.uploadId() + "/parts/" + n, headers,
                                () -> RestFsClient.form().addBinaryBody("file", data, ContentType.APPLICATION_OCTET_STREAM,
                                        "part").build(), true, Void.class);
                        accepted(data.length);
                    }
                } catch (IOException e) {
                    stopped.set(true);
                    throw new RestFsException(e);
                } catch (RuntimeException e) {
                    stopped.set(true);
                    throw e;
                }
            }, client.workers));
        }
        CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new)).join();
    }

    private FileMetadata awaitMerge(UploadSession session) {
        long start = System.nanoTime();
        int delay = 200;
        emit(UploadPhase.MERGING);
        while (true) {
            ready();
            if (session.file() != null && session.status().equals("COMPLETED")) return session.file();
            if (!Set.of("PENDING","UPLOADING","MERGING","RECOVERING").contains(session.status()))
                throw new RestFsException(session.errorCode() == null ? session.status() : session.errorCode(), session.uploadId());
            if ((System.nanoTime() - start) / 1_000_000 > client.mergeTimeout)
                throw new RestFsException("MERGE_TIMEOUT", session.uploadId());
            RestFsHttpClient.sleep(delay);
            delay = delay == 200 ? 500 : Math.min(3000, delay * 2);
            session = client.progress(session.uploadId());
        }
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    private String hashFile() throws IOException {
        var digest = sha();
        try (var in = new DigestInputStream(Files.newInputStream(path), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String fingerprint(FileChannel channel) throws IOException {
        var digest = sha();
        int len = (int) Math.min(size, 65536);
        digest.update(read(channel, 0, len));
        digest.update(read(channel, size - len, len));
        return path.toAbsolutePath().normalize().getFileName() + ":" + Files.getLastModifiedTime(path).toMillis() + ":" + HexFormat.of().formatHex(digest.digest());
    }

    private static byte[] read(FileChannel channel, long start, int len) throws IOException {
        var buffer = ByteBuffer.allocate(len);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, start + buffer.position()) < 0) throw new EOFException("File changed");
        }
        return buffer.array();
    }
}
