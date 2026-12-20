package io.restfs.sdk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.client5.http.entity.mime.MultipartEntityBuilder;
import org.apache.hc.client5.http.entity.mime.HttpMultipartMode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

public final class RestFsClient implements Closeable {
    private final String endpoint;
    private final TokenSigner signer;
    final String bucket;
    final String storage;
    final RestFsHttpClient http;
    final int preferredSize, parallelism;
    final long threshold, mergeTimeout;
    final ExecutorService workers;
    private final ExecutorService coordinators;

    public static RestFsClientBuilder builder() { return new RestFsClientBuilder(); }

    RestFsClient(RestFsClientBuilder b) {
        endpoint = b.endpoint;
        bucket = b.bucket;
        storage = b.storage;
        signer = new TokenSigner(b.appId, b.appSecret);
        http = new RestFsHttpClient(b, signer);
        threshold = b.threshold;
        preferredSize = b.partSize;
        parallelism = Math.min(b.parallelism, b.global);
        mergeTimeout = b.merge.toMillis();
        workers = Executors.newFixedThreadPool(b.global);
        coordinators = Executors.newFixedThreadPool(b.global);
    }

    static String id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{22}")) throw new IllegalArgumentException("Invalid ID");
        return value;
    }

    public StorageOptions storages() {
        return http.request("GET", "/storages", null, StorageOptions.class);
    }

    public UploadCapabilities capabilities() {
        return http.request("GET", "/upload-capabilities", null, UploadCapabilities.class);
    }

    public FileMetadata getFile(String fileId) {
        return http.request("GET", "/files/" + id(fileId), null, FileMetadata.class);
    }

    public void delete(String fileId) {
        http.request("DELETE", "/files/" + id(fileId), null, Void.class);
    }

    public FileMatch check(String checksum, long size, String bucket, String storage) {
        ObjectNode input = RestFsHttpClient.JSON.createObjectNode().put("checksum", checksum).put("size", size);
        if (bucket != null) input.put("bucket", bucket);
        if (storage != null) input.put("storageId", storage);
        return http.request("POST", "/files/check", input, FileMatch.class);
    }

    public UploadSession progress(String uploadId) {
        return http.request("GET", "/uploads/" + id(uploadId), null, UploadSession.class);
    }

    public void cancel(String uploadId) {
        http.request("DELETE", "/uploads/" + id(uploadId), null, Void.class);
    }

    public UploadGrant createUploadGrant(GrantOptions options) { return signer.grant(endpoint, options); }

    public String signedUrl(String fileId, Duration ttl) { return signedUrl(fileId, null, null, ttl); }

    public String signedUrl(String fileId, ThumbnailSize size, ImageFormat format, Duration ttl) {
        if (size == null && format != null) throw new IllegalArgumentException("Thumbnail size required");
        String scope = size == null ? "*" : size.name() + (format == null ? "" : "-" + format.name());
        String query = size == null ? "" : "?thumbnail=" + size.name().toLowerCase(Locale.ROOT);
        if (format != null) query += "&format=" + (format == ImageFormat.JPEG ? "jpg" : format.name().toLowerCase(Locale.ROOT));
        return endpoint + "/api/v1/signed/" + signer.download(id(fileId), scope, ttl) + query;
    }

    public FileMetadata upload(Path path) { return upload(path, UploadOptions.builder().build()); }

    public FileMetadata upload(Path path, UploadOptions options) {
        return new UploadTask(this, path, options, null).run();
    }

    public CompletableFuture<FileMetadata> uploadAsync(Path path) {
        return startUpload(path, UploadOptions.builder().build()).result();
    }

    public UploadTask startUpload(Path path, UploadOptions options) { return resumeUpload(path, options, null); }

    public UploadTask resumeUpload(Path path, UploadOptions options, UploadCheckpoint checkpoint) {
        UploadTask task = new UploadTask(this, path, options, checkpoint);
        coordinators.execute(task::run);
        return task;
    }

    public FileMetadata upload(byte[] data, String filename, String type) {
        return upload(() -> new ByteArrayInputStream(data), data.length,
                UploadOptions.builder().filename(filename).contentType(type).build());
    }

    public FileMetadata upload(InputStream stream, long size, String filename, String type) {
        return simple(() -> stream, size, UploadOptions.builder().filename(filename).contentType(type).build(), false, null);
    }

    public FileMetadata upload(Supplier<InputStream> source, long size, UploadOptions options) {
        return simple(source, size, options, true, null);
    }

    static MultipartEntityBuilder form() {
        return MultipartEntityBuilder.create().setMode(HttpMultipartMode.EXTENDED).setCharset(StandardCharsets.UTF_8);
    }

    static String key(UploadOptions options) {
        return options.idempotencyKey() == null ? UUID.randomUUID().toString() : options.idempotencyKey();
    }

    FileMetadata simple(Supplier<InputStream> source, long size, UploadOptions o, boolean repeatable, String digest) {
        if (size < 0 || size > capabilities().maxSimpleUploadSize())
            throw new IllegalArgumentException("Use Path for multipart uploads");
        String name = Objects.requireNonNull(o.filename());
        if (name.isBlank() || name.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Invalid filename");
        var type = ContentType.parse(o.contentType() == null ? "application/octet-stream" : o.contentType());
        var headers = new HashMap<String,String>();
        headers.put("Idempotency-Key", key(o));
        if (digest != null) headers.put("X-Checksum-SHA256", digest);
        return http.send("POST", "/files", headers, () -> {
            var form = form();
            if (o.visibility() != null) form.addTextBody("visibility", o.visibility().name());
            String target = o.bucket() == null ? bucket : o.bucket();
            String backend = o.storageId() == null ? storage : o.storageId();
            if (target != null) form.addTextBody("bucket", target);
            if (backend != null) form.addTextBody("storageId", backend);
            return form.addBinaryBody("file", source.get(), type, name).build();
        }, repeatable, FileMetadata.class);
    }

    private ClassicHttpResponse content(String fileId, Map<String,String> headers) {
        return http.open("GET", "/files/" + id(fileId) + "/content", headers, () -> null, true);
    }

    public InputStream openStream(String fileId) throws IOException {
        var response = content(fileId, Map.of());
        try {
            return new FilterInputStream(response.getEntity().getContent()) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { response.close(); }
                }
            };
        } catch (IOException | RuntimeException ex) {
            response.close();
            throw ex;
        }
    }

    public void download(String fileId, OutputStream out) throws IOException {
        try (var in = openStream(fileId)) { in.transferTo(out); }
    }

    public void download(String fileId, Path path) throws IOException { download(fileId, path, new DownloadOptions(false)); }

    public void download(String fileId, Path path, DownloadOptions options) throws IOException {
        Path part = path.resolveSibling(path.getFileName() + "." + id(fileId) + ".part");
        Path tag = part.resolveSibling(part.getFileName() + ".etag");
        long offset = options.resumable() && Files.exists(part) && Files.exists(tag) ? Files.size(part) : 0;
        var headers = new HashMap<String,String>();
        if (offset > 0) {
            headers.put("Range", "bytes=" + offset + "-");
            headers.put("If-Range", Files.readString(tag));
        }
        try (var response = content(fileId, headers)) {
            boolean append = response.getCode() == 206;
            var range = response.getFirstHeader("Content-Range");
            var etag = response.getFirstHeader("ETag");
            if (append && (offset <= 0 || range == null || !range.getValue().startsWith("bytes " + offset + "-")
                    || etag == null || !etag.getValue().equals(headers.get("If-Range"))))
                throw new IOException("Invalid partial response");
            try (var out = Files.newOutputStream(part, StandardOpenOption.CREATE,
                    append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING)) {
                if (etag != null) Files.writeString(tag, etag.getValue());
                else Files.deleteIfExists(tag);
                response.getEntity().writeTo(out);
            }
        }
        Files.move(part, path, StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(tag);
    }

    @Override public void close() throws IOException {
        coordinators.shutdownNow();
        workers.shutdownNow();
        http.close();
    }
}
