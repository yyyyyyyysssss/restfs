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

    ManagedStorage(StorageProvider delegate) { this.delegate = delegate; }

    private synchronized void acquire() {
        if (retired) throw ApiException.conflict("Storage configuration changed, retry");
        active++;
    }

    private synchronized void release() {
        if (--active == 0 && retired) delegate.close();
    }

    @Override public synchronized void close() {
        if (retired) return;
        retired = true;
        if (active == 0) delegate.close();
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
        try { delegate.change(change); } finally { release(); }
    }

    @Override public Page browse(String bucket, String path, String cursor) {
        acquire();
        try { return delegate.browse(bucket, path, cursor); } finally { release(); }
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
        try { return delegate.createFile(dest, data, size, contentType); } finally { release(); }
    }

    @Override public String upload(ObjectKey key, String contentType, Supplier<InputStream> data, long size) {
        acquire();
        try { return delegate.upload(key, contentType, data, size); } finally { release(); }
    }

    @Override public void discardUpload(ObjectKey key) {
        acquire();
        try { delegate.discardUpload(key); } finally { release(); }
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
        try { return delegate.complete(key, uploadId, parts, contentType); } finally { release(); }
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
        try { return delegate.put(key, contentType, bytes); } finally { release(); }
    }

    @Override public void deleteWithVariants(ObjectKey original, Set<String> names) {
        acquire();
        try { delegate.deleteWithVariants(original, names); } finally { release(); }
    }

    @Override public void delete(ObjectKey key) {
        acquire();
        try { delegate.delete(key); } finally { release(); }
    }
}
