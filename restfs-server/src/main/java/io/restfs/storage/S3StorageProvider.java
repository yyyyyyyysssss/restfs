package io.restfs.storage;

import io.restfs.api.ApiException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.function.Supplier;

@RequiredArgsConstructor
@Slf4j
public class S3StorageProvider implements StorageProvider {
    private final S3Client client;

    private final S3Presigner presigner;
    private final int presignSeconds;
    private final int previewCacheSeconds;

    public S3StorageProvider(S3Client client) { this(client, null, 0, 0); }

    @Override public void close() {
        try { client.close(); } finally { if (presigner != null) presigner.close(); }
    }

    @Override public Optional<URI> redirect(Download download) {
        if (presigner == null) return Optional.empty();
        long seconds = presignSeconds;
        if (download.expires() != null) {
            // The presigner starts its own clock after request construction. Leave room for that delay.
            long remaining = Duration.between(Instant.now(), download.expires()).toSeconds();
            seconds = Math.min(seconds, remaining > 1 ? remaining - 1 : remaining);
        }
        if (seconds < 1) return Optional.empty();
        var duration = Duration.ofSeconds(seconds);
        var key = download.key();
        // Absolute Expires prevents a late GET from starting a fresh cache lifetime.
        boolean cache = download.disposition() == null && previewCacheSeconds > 0;
        var until = Instant.now().plusSeconds(Math.min(seconds, previewCacheSeconds));
        if (download.expires() != null && until.isAfter(download.expires())) until = download.expires();
        var expires = cache ? until : null;
        var signed = call("PresignGetObject", () -> presigner.presignGetObject(p -> p.signatureDuration(duration)
                .getObjectRequest(g -> g.bucket(key.bucket()).key(objectName(key))
                        .responseContentType(download.contentType()).responseContentDisposition(download.disposition())
                        .responseCacheControl(cache ? "private, must-revalidate" : "no-store")
                        .responseExpires(expires))));
        if (download.expires() != null && signed.expiration().isAfter(download.expires())) return Optional.empty();
        return Optional.of(signed.httpRequest().getUri());
    }

    @Override public void change(Change c) {
        if (c.action() == Action.RENAME) throw ApiException.invalid("S3 cannot rename in place");
        String prefix = c.source() + "/";
        call(() -> {
            var objects = client.listObjectsV2(b -> b.bucket(c.bucket()).prefix(prefix).maxKeys(2));
            if (c.action() == Action.MKDIR) {
                if (!objects.contents().isEmpty() || stat(new ObjectKey(c.bucket(), c.source())).isPresent())
                    throw ApiException.conflict("Name already exists");
                try {
                    client.putObject(b -> b.bucket(c.bucket()).key(prefix).ifNoneMatch("*"), RequestBody.empty());
                } catch (S3Exception e) {
                    if (e.statusCode() == 412) throw ApiException.conflict("Name already exists");
                    throw e;
                }
            } else {
                if (objects.contents().size() != 1 || !prefix.equals(objects.contents().getFirst().key())
                        || objects.contents().getFirst().size() != 0 || Boolean.TRUE.equals(objects.isTruncated()))
                    throw ApiException.conflict("Folder is not empty");
                client.deleteObject(b -> b.bucket(c.bucket()).key(prefix));
            }
            return null;
        });
    }

    @Override public PaginationStrategy paginationStrategy() { return PaginationStrategy.NATIVE; }

    @Override public Page browse(String bucket, String path, String cursor, int limit, boolean refresh) {
        String prefix = path.isEmpty() ? "" : path + "/";
        var result = call(() -> client.listObjectsV2(b -> b.bucket(bucket).prefix(prefix)
                .delimiter("/").maxKeys(limit).continuationToken(cursor)));
        var entries = new java.util.ArrayList<Item>();
        result.commonPrefixes().forEach(dir -> entries.add(new Item(
                dir.prefix().substring(prefix.length(), dir.prefix().length() - 1), true, 0)));
        result.contents().forEach(file -> entries.add(new Item(file.key().substring(prefix.length()), false, file.size(), file.lastModified() == null ? null : file.lastModified().toEpochMilli())));
        entries.removeIf(item -> !StorageBrowser.valid(item.name()));
        return new Page(entries, result.nextContinuationToken());
    }

    record ProbeObject(String bucket, String key, String version, String payload) {}

    ProbeObject createProbe(String bucket) {
        var key = ".restfs-probe/" + io.restfs.support.SecureRandomUtils.newObjectKey() + ".tmp";
        var payload = io.restfs.support.SecureRandomUtils.newObjectKey();
        var result = call("Create direct download probe", () -> client.putObject(b -> b.bucket(bucket)
                .key(key).ifNoneMatch("*").contentType("application/octet-stream").cacheControl("no-store"),
                RequestBody.fromString(payload)));
        return new ProbeObject(bucket, key, result.versionId(), payload);
    }

    void deleteProbe(ProbeObject probe) {
        call("Remove direct download probe", () -> client.deleteObject(b -> b.bucket(probe.bucket())
                .key(probe.key()).versionId(probe.version())));
    }

    void probe(String bucket) {
        call(() -> client.headBucket(b -> b.bucket(bucket)));
    }

    @Override
    public StorageType type() {
        return StorageType.S3;
    }

    @Override
    public ManagedLayout managedLayout() { return ManagedLayout.FLAT; }

    private String objectName(ObjectKey key) {
        if (key.externalPath() != null) return key.externalPath();
        return key.appId() == null ? key.key() : managedLayout().path(key);
    }

    @Override
    public int minimumPartSize() {
        return 5 * 1024 * 1024;
    }

    private <T> T call(Supplier<T> action) {
        return call("S3 operation", action);
    }

    private <T> T call(String operation, Supplier<T> action) {
        try {
            return action.get();
        } catch (SdkException ex) {
            throw new StorageException(operation, ex);
        }
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        return create(dest, RequestBody.fromInputStream(data, size), contentType);
    }

    @Override
    public boolean createStagedFile(Destination dest, java.nio.file.Path file, long size, String contentType) {
        // Signing and HTTP retries can require separate streams, even for a zero-byte placeholder.
        var streams = ContentStreamProvider.fromInputStreamSupplier(() -> {
            try { return java.nio.file.Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS); }
            catch (IOException ex) { throw new StorageException(ex); }
        });
        return create(dest, RequestBody.fromContentProvider(streams, size, contentType), contentType);
    }

    private boolean create(Destination dest, RequestBody body, String contentType) {
        return call(() -> {
            try {
                client.putObject(b -> {
                    b.bucket(dest.bucket()).key(dest.path()).contentType(contentType);
                    if (!dest.replace()) b.ifNoneMatch("*");
                }, body);
                return true;
            } catch (S3Exception e) {
                if (e.statusCode() == 412) return false;
                throw e;
            }
        });
    }

    @Override
    public String upload(ObjectKey key, String contentType, Supplier<InputStream> data, long size) {
        var body = RequestBody.fromContentProvider(ContentStreamProvider.fromInputStreamSupplier(data), size, contentType);
        var result = call(() -> client.putObject(b -> b.bucket(key.bucket()).key(objectName(key))
                .contentType(contentType).contentLength(size), body));
        return result.eTag().replace("\"", "");
    }

    @Override
    public String initiate(ObjectKey key, String contentType) {
        return call(() -> client.createMultipartUpload(b -> b.bucket(key.bucket()).key(objectName(key))
                .contentType(contentType)).uploadId());
    }

    @Override
    public String writePart(ObjectKey key, String uploadId, int number, long offset, Supplier<InputStream> data, long size) {
        var body = RequestBody.fromContentProvider(ContentStreamProvider.fromInputStreamSupplier(data),
                size, "application/octet-stream");
        // Keep the backend's exact ETag for CompleteMultipartUpload, including quotes.
        return call(() -> client.uploadPart(b -> b.bucket(key.bucket()).key(objectName(key))
                .uploadId(uploadId).partNumber(number).contentLength(size), body).eTag());
    }

    @Override
    public Optional<String> complete(ObjectKey key, String uploadId, List<Part> parts, String contentType) {
        var ordered = parts.stream().map(p -> CompletedPart.builder()
                .partNumber(p.number()).eTag(p.etag()).build()).toList();
        call(() -> client.completeMultipartUpload(b -> b.bucket(key.bucket()).key(objectName(key))
                .uploadId(uploadId).multipartUpload(m -> m.parts(ordered))));
        return Optional.empty();
    }

    @Override
    public void abort(ObjectKey key, String uploadId) {
        call(() -> {
            try {
                client.abortMultipartUpload(b -> b.bucket(key.bucket()).key(objectName(key)).uploadId(uploadId));
            } catch (NoSuchUploadException alreadyRemoved) {
                // The previous abort may have succeeded before the session was updated.
            }
            return null;
        });
    }

    @Override
    public Optional<Metadata> stat(ObjectKey key) {
        return call("HeadObject", () -> {
            try {
                var response = client.headObject(b -> b.bucket(key.bucket()).key(objectName(key)));
                return Optional.of(new Metadata(response.eTag().replace("\"", ""), response.contentLength(), response.contentType()));
            } catch (S3Exception ex) {
                if (ex.statusCode() == 404) return Optional.empty();
                throw ex;
            }
        });
    }

    @Override
    public InputStream openSequential(ObjectKey key, long size) {
        if (size == 0) return InputStream.nullInputStream();
        var response = getObject(key);
        return new RangeInputStream(response, size) {
            @Override protected void closeSource(boolean complete) throws IOException {
                if (complete) response.close();
                else response.abort();
            }
        };
    }

    private ResponseInputStream<GetObjectResponse> getObject(ObjectKey key) {
        return call("GetObject without Range", () -> client.getObject(b -> b.bucket(key.bucket()).key(objectName(key))));
    }

    private ResponseInputStream<GetObjectResponse> getRange(ObjectKey key, long start, long length, String etag) {
        String range = "bytes=" + start + "-" + Math.addExact(start, length - 1);
        var stream = call("GetObject " + range, () -> client.getObject(b -> b.bucket(key.bucket())
                .key(objectName(key)).range(range).ifMatch(etag)));
        var meta = stream.response();
        // A proxy returning the entire object for a seek would otherwise silently serve byte zero.
        if ((etag != null && !etag.equals(meta.eTag()))
                || (meta.contentRange() != null && !RangeInputStream.matches(meta.contentRange(), start, start + length - 1))
                || (meta.contentRange() == null && start != 0)
                || (meta.contentLength() != null && meta.contentLength() != length)) {
            stream.abort();
            throw new StorageException("Unexpected S3 response for " + range);
        }
        return stream;
    }

    @Override
    public InputStream open(ObjectKey key, long offset, long length) {
        return openVersion(key, offset, length, null);
    }

    @Override public InputStream openVersion(ObjectKey key, long offset, long length, String expected) {
        long end = RangeInputStream.endExclusive(offset, length);
        if (length == 0) return InputStream.nullInputStream();
        // Browsers often request bytes=0- and then seek after reading just the MP4 header.
        return new InputStream() {
            private static final int INITIAL_WINDOW = 4 * 1024 * 1024;
            private static final int CONTINUATION_WINDOW = 32 * 1024 * 1024;
            private final byte[] single = new byte[1];
            private long position = offset;
            private long limit = offset + Math.min(length, INITIAL_WINDOW);
            private boolean fullResponse;
            private ResponseInputStream<GetObjectResponse> current = firstRequest();
            private final String etag = current.response().eTag();
            private boolean closed;

            private ResponseInputStream<GetObjectResponse> firstRequest() {
                try {
                    return getRange(key, offset, limit - offset, expected == null ? null : "\"" + expected + "\"");
                } catch (StorageException failure) {
                    // Never discard a potentially large prefix to emulate a nonzero seek.
                    if (expected != null || offset != 0 || !(failure.getCause() instanceof SdkClientException sdk)
                            || !(sdk.getCause() instanceof SocketException socket)
                            || !"Connection reset".equalsIgnoreCase(socket.getMessage())) throw failure;
                    log.warn("S3 GetObject bytes=0-{} reset after {} attempts, trying GET without Range",
                            limit - 1, sdk.numAttempts());
                    var response = getObject(key);
                    fullResponse = true;
                    limit = end;
                    return response;
                }
            }

            @Override public int read() throws IOException {
                return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
            }

            @Override public int read(byte[] bytes, int off, int len) throws IOException {
                java.util.Objects.checkFromIndexSize(off, len, bytes.length);
                if (closed) throw new IOException("Stream closed");
                if (len == 0) return 0;
                if (position == end) return -1;
                if (position == limit) {
                    current.close();
                    // Pin subsequent requests to the same version.
                    if (etag == null || etag.isBlank()) throw new IOException("Missing S3 ETag");
                    long next = Math.min(end - position, CONTINUATION_WINDOW);
                    current = getRange(key, position, next, etag);
                    limit += next;
                }
                int count = current.read(bytes, off, (int) Math.min(len, limit - position));
                if (count < 0) throw new EOFException("Incomplete S3 range at byte " + position);
                position += count;
                return count;
            }

            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                if (position < limit || (fullResponse && !Long.valueOf(position).equals(current.response().contentLength())))
                    current.abort();
                else current.close();
            }
        };
    }

    @Override
    public Metadata put(ObjectKey key, String contentType, byte[] bytes) {
        var result = call(() -> client.putObject(b -> b.bucket(key.bucket()).key(objectName(key)).contentType(contentType),
                RequestBody.fromBytes(bytes)));
        return new Metadata(result.eTag().replace("\"", ""), bytes.length);
    }

    @Override
    public void deleteWithVariants(ObjectKey original, Set<String> names) {
        call("DeleteObject with thumbnails", () -> {
            var variants = names.stream().map(name -> objectName(original.sibling(name))).collect(java.util.stream.Collectors.toSet());
            var found = new java.util.HashSet<String>();
            try {
                var pages = client.listObjectsV2Paginator(b -> b.bucket(original.bucket())
                        .prefix(objectName(original) + ".thumb-"));
                for (var item : pages.contents()) {
                    if (variants.contains(item.key())) found.add(item.key());
                }
            } catch (S3Exception ex) {
                if (ex.statusCode() != 403 && ex.statusCode() != 501) throw ex;
                // Some accounts have DeleteObject but no ListBucket permission.
                found.addAll(variants);
            }
            if (found.isEmpty()) {
                delete(original);
                return null;
            }
            found.add(objectName(original));
            try {
                deleteBatch(original.bucket(), found);
            } catch (S3Exception ex) {
                String code = ex.awsErrorDetails() == null ? "" : ex.awsErrorDetails().errorCode();
                if (ex.statusCode() != 405 && ex.statusCode() != 501 &&
                        !"MissingContentMD5".equals(code) && !"InvalidDigest".equals(code)) throw ex;
                for (String name : found) deleteOne(original.bucket(), name);
            }
            return null;
        });
    }

    private void deleteBatch(String bucket, Set<String> names) {
        var objects = names.stream().map(name -> ObjectIdentifier.builder().key(name).build()).toList();
        var result = client.deleteObjects(b -> b.bucket(bucket)
                .delete(d -> d.objects(objects).quiet(true)));
        if (!result.errors().isEmpty()) throw new StorageException("S3 batch deletion failed: "
                + result.errors().getFirst().code());
    }

    private void deleteOne(String bucket, String name) {
        client.deleteObject(b -> b.bucket(bucket).key(name));
    }

    @Override
    public void delete(ObjectKey key) {
        call("DeleteObject", () -> {
            try {
                deleteOne(key.bucket(), objectName(key));
            } catch (SdkClientException ex) {
                // Only generated keys are safe to retry after an ambiguous response.
                if (key.externalPath() != null) throw ex;
                log.warn("S3 DeleteObject failed ({}), retrying via DeleteObjects", ex.getClass().getSimpleName());
                try {
                    deleteBatch(key.bucket(), Set.of(objectName(key)));
                } catch (SdkClientException retry) {
                    // A lost response does not tell us whether the object was removed.
                    retry.addSuppressed(ex);
                    try {
                        if (stat(key).isEmpty()) return null;
                    } catch (StorageException check) {
                        retry.addSuppressed(check);
                    }
                    throw new StorageException("S3 DeleteObjects retry could not confirm deletion", retry);
                } catch (SdkException | StorageException retry) {
                    retry.addSuppressed(ex);
                    throw retry;
                }
            }
            return null;
        });
    }
}
