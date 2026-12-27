package io.restfs.storage;

import io.restfs.support.RequestLog;
import io.restfs.api.ApiException;
import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.function.Supplier;

/** A retired client stays alive until its last operation or open response stream ends. */
@lombok.extern.slf4j.Slf4j
final class ManagedStorage implements StorageProvider {
    private final StorageProvider delegate;
    private final String ref;
    private final long slowNanos;
    private boolean retired;
    private int active;

    private final DirectoryCache directories;
    private final Object namespace = new Object();

    ManagedStorage(StorageProvider delegate) { this(delegate, new DirectoryCache()); }

    ManagedStorage(StorageProvider delegate, DirectoryCache directories) {
        this(delegate, directories, "test", java.time.Duration.ofSeconds(1));
    }

    ManagedStorage(StorageProvider delegate, DirectoryCache directories, String id, java.time.Duration threshold) {
        this.ref = RequestLog.reference(id);
        this.slowNanos = threshold.toNanos();
        this.delegate = delegate;
        this.directories = directories;
    }

    private void measure(String operation, Runnable action) {
        measure(operation, () -> { action.run(); return null; });
    }

    private <T> T measure(String operation, Supplier<T> action) {
        var backend = type();
        RequestLog.storage(backend.name(), ref);
        long start = System.nanoTime();
        T result;
        try {
            result = action.get();
        } catch (RuntimeException ex) {
            if (!(ex instanceof ApiException api) || api.getCode().status().is5xxServerError())
                log.warn("storage.failed backend={} storageRef={} operation={} durationMs={} error={}",
                        backend, ref, operation, (System.nanoTime() - start) / 1_000_000, ex.getClass().getSimpleName());
            throw ex;
        }
        long elapsed = System.nanoTime() - start;
        // Streaming uploads and merges depend on object size. Time stream opening, not download duration.
        boolean transfer = switch (operation) {
            case "upload", "writePart", "complete", "put", "createFile" -> true;
            default -> false;
        };
        if (!transfer && elapsed >= slowNanos)
            log.warn("storage.slow backend={} storageRef={} operation={} durationMs={}", backend, ref, operation, elapsed / 1_000_000);
        else if (log.isDebugEnabled())
            log.debug("storage.complete backend={} storageRef={} operation={} durationMs={}", backend, ref, operation, elapsed / 1_000_000);
        return result;
    }

    private void invalidate(ObjectKey object) {
        if (paginationStrategy() == PaginationStrategy.NATIVE) return;
        if (type() == StorageType.SMB) {
            directories.retire(namespace);
            return;
        }
        // Uploads may create the application directory and any shard directories.
        boolean managed = object.externalPath() == null;
        String path = managed ? managedLayout().path(object) : object.externalPath();
        String parent = path.substring(0, Math.max(0, path.lastIndexOf('/')));
        directories.invalidate(namespace, object.bucket(), parent, managed);
    }

    private synchronized void acquire() {
        if (retired) throw ApiException.conflict("Storage configuration changed, retry");
        active++;
    }

    private void release() {
        synchronized (this) {
            if (--active != 0 || !retired) return;
        }
        dispose();
    }

    @Override public void close() {
        synchronized (this) {
            if (retired) return;
            retired = true;
            if (active != 0) return;
        }
        dispose();
    }

    private void dispose() {
        if (paginationStrategy() == PaginationStrategy.CACHED) directories.retire(namespace);
        delegate.close();
    }

    private InputStream stream(Supplier<InputStream> open) {
        acquire();
        try {
            return new FilterInputStream(open.get()) {
                private boolean closed;
                @Override public synchronized void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    try { super.close(); } finally { release(); }
                }
            };
        } catch (RuntimeException | Error e) {
            release();
            throw e;
        }
    }

    @Override public void moveExternal(Change rename, String targetFolder) {
        if (rename.action() != Action.RENAME) throw ApiException.invalid("Expected rename");
        var target = new Destination(rename.bucket(), targetFolder, rename.newName());
        acquire();
        try { measure("moveExternal", () -> delegate.moveExternal(rename, targetFolder)); }
        finally {
            if (type() == StorageType.SMB) directories.retire(namespace);
            else {
                directories.invalidate(namespace, rename.bucket(), rename.path(), false);
                directories.invalidate(namespace, rename.bucket(), targetFolder, false);
                if (rename.directory()) {
                    directories.subtree(namespace, rename.bucket(), rename.source());
                    directories.subtree(namespace, rename.bucket(), target.path());
                }
            }
            release();
        }
    }

    @Override public void deleteDavCollection(String bucket, String path) {
        acquire();
        try { measure("deleteDavCollection", () -> delegate.deleteDavCollection(bucket, path)); }
        finally {
            directories.retire(namespace);
            release();
        }
    }

    @Override public void change(Change change) {
        acquire();
        try {
            measure("change", () -> delegate.change(change));
            if (type() == StorageType.SMB) directories.retire(namespace);
            else if (paginationStrategy() == PaginationStrategy.CACHED) {
                directories.invalidate(namespace, change.bucket(), change.path(), false);
                if (change.directory()) {
                    directories.subtree(namespace, change.bucket(), change.source());
                    if (change.action() == Action.RENAME) directories.subtree(namespace, change.bucket(), change.target());
                }
            }
        } finally { release(); }
    }

    @Override public ManagedLayout managedLayout() { return delegate.managedLayout(); }
    @Override public PaginationStrategy paginationStrategy() { return delegate.paginationStrategy(); }

    @Override public Page browse(String bucket, String path, String cursor, int limit, boolean refresh) {
        acquire();
        try {
            if (paginationStrategy() == PaginationStrategy.NATIVE)
                return measure("browse", () -> delegate.browse(bucket, path, cursor, limit, refresh));
            if (refresh && type() == StorageType.SMB) directories.retire(namespace);
            return measure("browse", () -> directories.browse(namespace, delegate, bucket, path, cursor, limit, refresh));
        } finally { release(); }
    }

    @Override public StorageType type() {
        return delegate.type();
    }

    @Override public Optional<URI> redirect(Download download) {
        acquire();
        try { return measure("redirect", () -> delegate.redirect(download)); } finally { release(); }
    }

    @Override public int minimumPartSize() {
        return delegate.minimumPartSize();
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        return create(dest, () -> delegate.createFile(dest, data, size, contentType));
    }

    @Override public boolean createStagedFile(Destination dest, java.nio.file.Path file, long size, String contentType) {
        return create(dest, () -> delegate.createStagedFile(dest, file, size, contentType));
    }

    private boolean create(Destination dest, Supplier<Boolean> operation) {
        acquire();
        try {
            boolean created = measure("createFile", operation);
            if (type() == StorageType.SMB) directories.retire(namespace);
            else if (paginationStrategy() == PaginationStrategy.CACHED)
                directories.invalidate(namespace, dest.bucket(), dest.folder(), dest.parents());
            return created;
        } finally { release(); }
    }

    @Override public String upload(ObjectKey key, String contentType, Supplier<InputStream> data, long size) {
        acquire();
        try {
            var result = measure("upload", () -> delegate.upload(key, contentType, data, size));
            invalidate(key);
            return result;
        } finally { release(); }
    }

    @Override public void discardUpload(ObjectKey key) {
        acquire();
        try { measure("discardUpload", () -> delegate.discardUpload(key)); invalidate(key); } finally { release(); }
    }

    @Override public String initiate(ObjectKey key, String contentType) {
        acquire();
        try {
            var uploadId = measure("initiate", () -> delegate.initiate(key, contentType));
            invalidate(key);
            return uploadId;
        } finally { release(); }
    }

    @Override public String writePart(ObjectKey key, String uploadId, int number, long offset, Supplier<InputStream> data, long size) {
        acquire();
        try { return measure("writePart", () -> delegate.writePart(key, uploadId, number, offset, data, size)); } finally { release(); }
    }

    @Override public Optional<String> complete(ObjectKey key, String uploadId, List<Part> parts, String contentType) {
        acquire();
        try {
            var result = measure("complete", () -> delegate.complete(key, uploadId, parts, contentType));
            invalidate(key);
            return result;
        } finally { release(); }
    }

    @Override public void afterComplete(ObjectKey key, String uploadId) {
        acquire();
        try { measure("afterComplete", () -> delegate.afterComplete(key, uploadId)); invalidate(key); } finally { release(); }
    }

    @Override public void abort(ObjectKey key, String uploadId) {
        acquire();
        try { measure("abort", () -> delegate.abort(key, uploadId)); invalidate(key); } finally { release(); }
    }

    @Override public Optional<Metadata> stat(ObjectKey key) {
        acquire();
        try { return measure("stat", () -> delegate.stat(key)); } finally { release(); }
    }

    @Override public InputStream openVersion(ObjectKey key, long offset, long length, String expected) {
        return stream(() -> measure("openVersion", () -> delegate.openVersion(key, offset, length, expected)));
    }

    @Override public InputStream open(ObjectKey key, long offset, long length) {
        return stream(() -> measure("open", () -> delegate.open(key, offset, length)));
    }

    @Override public InputStream openSequential(ObjectKey key, long size) {
        return stream(() -> measure("openSequential", () -> delegate.openSequential(key, size)));
    }

    @Override public Metadata put(ObjectKey key, String contentType, byte[] bytes) {
        acquire();
        try {
            var result = measure("put", () -> delegate.put(key, contentType, bytes));
            invalidate(key);
            return result;
        } finally { release(); }
    }

    @Override public void deleteWithVariants(ObjectKey original, Set<String> names) {
        acquire();
        try { measure("deleteWithVariants", () -> delegate.deleteWithVariants(original, names)); invalidate(original); } finally { release(); }
    }

    @Override public void delete(ObjectKey key) {
        acquire();
        try { measure("delete", () -> delegate.delete(key)); invalidate(key); } finally { release(); }
    }
}
