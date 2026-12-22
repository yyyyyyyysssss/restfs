package io.restfs.storage;

import io.restfs.api.ApiException;
import java.io.*;
import java.util.*;
import java.util.function.Supplier;

/** A retired client stays alive until its last operation or open response stream ends. */
final class ManagedStorage implements StorageProvider {
    private final StorageProvider delegate;
    private boolean retired;
    private int active;

    private final DirectoryCache directories;
    private final Object namespace = new Object();

    ManagedStorage(StorageProvider delegate) { this(delegate, new DirectoryCache()); }

    ManagedStorage(StorageProvider delegate, DirectoryCache directories) {
        this.delegate = delegate;
        this.directories = directories;
    }

    private void invalidate(ObjectKey object) {
        if (paginationStrategy() == PaginationStrategy.NATIVE) return;
        if (object.externalPath() != null) {
            String path = object.externalPath();
            directories.invalidate(namespace, object.bucket(), path.substring(0, Math.max(0, path.lastIndexOf('/'))), false);
            return;
        }
        String key = object.key();
        String folder = type() == StorageType.WEBDAV ? object.bucket()
                : key.length() < 4 ? "" : key.substring(0, 2) + "/" + key.substring(2, 4);
        directories.invalidate(namespace, object.bucket(), folder, true);
    }

    private synchronized void acquire() {
        if (retired) throw ApiException.conflict("Storage configuration changed, retry");
        active++;
    }

    private synchronized void release() {
        if (--active == 0 && retired) dispose();
    }

    @Override public synchronized void close() {
        if (retired) return;
        retired = true;
        if (active == 0) dispose();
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

    @Override public void change(Change change) {
        acquire();
        try {
            delegate.change(change);
            if (paginationStrategy() == PaginationStrategy.CACHED) {
                directories.invalidate(namespace, change.bucket(), change.path(), false);
                if (change.directory()) {
                    directories.subtree(namespace, change.bucket(), change.source());
                    if (change.action() == Action.RENAME) directories.subtree(namespace, change.bucket(), change.target());
                }
            }
        } finally { release(); }
    }

    @Override public PaginationStrategy paginationStrategy() { return delegate.paginationStrategy(); }

    @Override public Page browse(String bucket, String path, String cursor, int limit, boolean refresh) {
        acquire();
        try {
            if (paginationStrategy() == PaginationStrategy.NATIVE)
                return delegate.browse(bucket, path, cursor, limit, refresh);
            return directories.browse(namespace, delegate, bucket, path, cursor, limit, refresh);
        } finally { release(); }
    }

    @Override public StorageType type() {
        return delegate.type();
    }

    @Override public int minimumPartSize() {
        return delegate.minimumPartSize();
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        acquire();
        try {
            boolean created = delegate.createFile(dest, data, size, contentType);
            if (paginationStrategy() == PaginationStrategy.CACHED)
                directories.invalidate(namespace, dest.bucket(), dest.folder(), dest.parents());
            return created;
        } finally { release(); }
    }

    @Override public String upload(ObjectKey key, String contentType, Supplier<InputStream> data, long size) {
        acquire();
        try {
            var result = delegate.upload(key, contentType, data, size);
            invalidate(key);
            return result;
        } finally { release(); }
    }

    @Override public void discardUpload(ObjectKey key) {
        acquire();
        try { delegate.discardUpload(key); invalidate(key); } finally { release(); }
    }

    @Override public String initiate(ObjectKey key, String contentType) {
        acquire();
        try { return delegate.initiate(key, contentType); } finally { release(); }
    }

    @Override public String writePart(ObjectKey key, String uploadId, int number, Supplier<InputStream> data, long size) {
        acquire();
        try { return delegate.writePart(key, uploadId, number, data, size); } finally { release(); }
    }

    @Override public Optional<String> complete(ObjectKey key, String uploadId, List<Part> parts, String contentType) {
        acquire();
        try {
            var result = delegate.complete(key, uploadId, parts, contentType);
            invalidate(key);
            return result;
        } finally { release(); }
    }

    @Override public void afterComplete(ObjectKey key, String uploadId) {
        acquire();
        try { delegate.afterComplete(key, uploadId); } finally { release(); }
    }

    @Override public void abort(ObjectKey key, String uploadId) {
        acquire();
        try { delegate.abort(key, uploadId); } finally { release(); }
    }

    @Override public Optional<Metadata> stat(ObjectKey key) {
        acquire();
        try { return delegate.stat(key); } finally { release(); }
    }

    @Override public InputStream open(ObjectKey key, long offset, long length) {
        return stream(() -> delegate.open(key, offset, length));
    }

    @Override public InputStream openSequential(ObjectKey key, long size) {
        return stream(() -> delegate.openSequential(key, size));
    }

    @Override public Metadata put(ObjectKey key, String contentType, byte[] bytes) {
        acquire();
        try {
            var result = delegate.put(key, contentType, bytes);
            invalidate(key);
            return result;
        } finally { release(); }
    }

    @Override public void deleteWithVariants(ObjectKey original, Set<String> names) {
        acquire();
        try { delegate.deleteWithVariants(original, names); invalidate(original); } finally { release(); }
    }

    @Override public void delete(ObjectKey key) {
        acquire();
        try { delegate.delete(key); invalidate(key); } finally { release(); }
    }
}
