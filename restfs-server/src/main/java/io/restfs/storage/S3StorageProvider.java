package io.restfs.storage;

import io.restfs.api.ApiException;

import lombok.RequiredArgsConstructor;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.function.Supplier;

@RequiredArgsConstructor
public class S3StorageProvider implements StorageProvider {
    private final S3Client client;

    @Override
    public void close() { client.close(); }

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

    @Override public Page browse(String bucket, String path, String cursor) {
        String prefix = path.isEmpty() ? "" : path + "/";
        var result = call(() -> client.listObjectsV2(b -> b.bucket(bucket).prefix(prefix)
                .delimiter("/").maxKeys(100).continuationToken(cursor)));
        var entries = new java.util.ArrayList<Item>();
        result.commonPrefixes().forEach(dir -> entries.add(new Item(
                dir.prefix().substring(prefix.length(), dir.prefix().length() - 1), true, 0)));
        result.contents().forEach(file -> entries.add(new Item(file.key().substring(prefix.length()), false, file.size(), file.lastModified() == null ? null : file.lastModified().toEpochMilli())));
        entries.removeIf(item -> !StorageBrowser.valid(item.name()));
        return new Page(entries, result.nextContinuationToken());
    }

    void probe(String bucket) {
        call(() -> client.headBucket(b -> b.bucket(bucket)));
    }

    @Override
    public StorageType type() {
        return StorageType.S3;
    }

    @Override
    public int minimumPartSize() {
        return 5 * 1024 * 1024;
    }

    private <T> T call(Supplier<T> action) {
        try {
            return action.get();
        } catch (SdkException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        return call(() -> {
            try {
                client.putObject(b -> {
                    b.bucket(dest.bucket()).key(dest.path()).contentType(contentType);
                    if (!dest.replace()) b.ifNoneMatch("*");
                }, RequestBody.fromInputStream(data, size));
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
        var result = call(() -> client.putObject(b -> b.bucket(key.bucket()).key(key.key())
                .contentType(contentType).contentLength(size), body));
        return result.eTag().replace("\"", "");
    }

    @Override
    public String initiate(ObjectKey key, String contentType) {
        return call(() -> client.createMultipartUpload(b -> b.bucket(key.bucket()).key(key.key())
                .contentType(contentType)).uploadId());
    }

    @Override
    public String writePart(ObjectKey key, String uploadId, int number, Supplier<InputStream> data, long size) {
        var body = RequestBody.fromContentProvider(ContentStreamProvider.fromInputStreamSupplier(data),
                size, "application/octet-stream");
        // Keep the backend's exact ETag for CompleteMultipartUpload, including quotes.
        return call(() -> client.uploadPart(b -> b.bucket(key.bucket()).key(key.key())
                .uploadId(uploadId).partNumber(number).contentLength(size), body).eTag());
    }

    @Override
    public Optional<String> complete(ObjectKey key, String uploadId, List<Part> parts) {
        var ordered = parts.stream().map(p -> CompletedPart.builder()
                .partNumber(p.number()).eTag(p.etag()).build()).toList();
        call(() -> client.completeMultipartUpload(b -> b.bucket(key.bucket()).key(key.key())
                .uploadId(uploadId).multipartUpload(m -> m.parts(ordered))));
        return Optional.empty();
    }

    @Override
    public void abort(ObjectKey key, String uploadId) {
        call(() -> {
            try {
                client.abortMultipartUpload(b -> b.bucket(key.bucket()).key(key.key()).uploadId(uploadId));
            } catch (NoSuchUploadException alreadyRemoved) {
                // The previous abort may have succeeded before the session was updated.
            }
            return null;
        });
    }

    @Override
    public Optional<Metadata> stat(ObjectKey key) {
        return call(() -> {
            try {
                var response = client.headObject(b -> b.bucket(key.bucket()).key(key.readKey()));
                return Optional.of(new Metadata(response.eTag().replace("\"", ""), response.contentLength()));
            } catch (S3Exception ex) {
                if (ex.statusCode() == 404) return Optional.empty();
                throw ex;
            }
        });
    }

    @Override
    public InputStream open(ObjectKey key, long offset, long length) {
        if (length == 0) return InputStream.nullInputStream();
        String range = "bytes=" + offset + "-" + Math.addExact(offset, length - 1);
        return call(() -> client.getObject(b -> b.bucket(key.bucket()).key(key.readKey()).range(range)));
    }

    @Override
    public Metadata put(ObjectKey key, String contentType, byte[] bytes) {
        var result = call(() -> client.putObject(b -> b.bucket(key.bucket()).key(key.key()).contentType(contentType),
                RequestBody.fromBytes(bytes)));
        return new Metadata(result.eTag().replace("\"", ""), bytes.length);
    }

    @Override
    public void deleteWithVariants(ObjectKey original, Set<String> names) {
        call(() -> {
            var found = new java.util.HashSet<String>();
            try {
                var pages = client.listObjectsV2Paginator(b -> b.bucket(original.bucket())
                        .prefix(original.key() + ".thumb-"));
                for (var item : pages.contents()) {
                    if (names.contains(item.key())) found.add(item.key());
                }
            } catch (S3Exception ex) {
                if (ex.statusCode() != 403 && ex.statusCode() != 501) throw ex;
                // Some accounts have DeleteObject but no ListBucket permission.
                found.addAll(names);
            }
            if (found.isEmpty()) {
                delete(original);
                return null;
            }
            found.add(original.key());
            var objects = found.stream().map(name -> ObjectIdentifier.builder().key(name).build()).toList();
            try {
                var result = client.deleteObjects(b -> b.bucket(original.bucket())
                        .delete(d -> d.objects(objects).quiet(true)));
                if (!result.errors().isEmpty()) throw new StorageException("S3 batch deletion failed: "
                        + result.errors().getFirst().code());
            } catch (S3Exception ex) {
                if (ex.statusCode() != 405 && ex.statusCode() != 501) throw ex;
                for (String name : found) delete(new ObjectKey(original.bucket(), name));
            }
            return null;
        });
    }

    @Override
    public void delete(ObjectKey key) {
        call(() -> client.deleteObject(b -> b.bucket(key.bucket()).key(key.readKey())));
    }
}
