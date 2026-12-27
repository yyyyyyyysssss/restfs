package io.restfs;

import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import io.restfs.storage.StorageProvider;
import io.restfs.storage.StorageRegistry;
import io.restfs.upload.UploadService;
import io.restfs.file.FileService;
import io.restfs.file.ChecksumWorker;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.file.Files;
import io.restfs.storage.S3StorageProvider;
import io.restfs.storage.ObjectKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

@org.springframework.test.context.ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "restfs.auth.master-key=" + TestApps.MASTER,
        "restfs.checksum.interval=1h", "management.endpoints.web.exposure.include=health,metrics",
        "spring.datasource.url=jdbc:h2:mem:s3;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "file.root=target/mixed", "file.bucket=test-bucket",
        "file.buckets=other-bucket", 
        "restfs.storage.allowed-hosts=127.0.0.1"
})
class S3ConfigurationTests {
    private static String managed(String name) {
        return "app-legacy/" + name;
    }
    private static final String PARTIAL = "a".repeat(32) + ".jpg";
    private static volatile byte[] davObject;

    @Test
    void davRangedUploadToS3AndOpen(@Autowired JdbcTemplate db,
            @org.springframework.boot.test.web.server.LocalServerPort int port) throws Exception {
        TestApps.seed(db,"dav-ranged",true);
        db.update("UPDATE app SET webdav_mode='READ_WRITE' WHERE app_id='dav-ranged'");
        String auth = "Basic " + java.util.Base64.getEncoder().encodeToString(
                ("dav-ranged:" + TestApps.SECRET).getBytes(StandardCharsets.UTF_8));
        var url = URI.create("http://127.0.0.1:" + port + "/dav/s3-test-bucket/raidrive.png");
        byte[] image = new byte[2314558];
        new java.util.Random(42).nextBytes(image);
        var request = HttpRequest.newBuilder(url).timeout(java.time.Duration.ofSeconds(10))
                .header("Authorization",auth).header("User-Agent","RaiDrive");
        try (var http = HttpClient.newHttpClient()) {
            var discard = HttpResponse.BodyHandlers.discarding();
            var empty = request.copy().PUT(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(201,http.send(empty,discard).statusCode());
            assertEquals(0,davObject.length);
            for (int chunk : new int[]{image.length, 1048576}) {
                if (chunk != image.length) assertEquals(204,http.send(empty,discard).statusCode());
                for (int offset = 0; offset < image.length; offset += chunk) {
                    int count = Math.min(chunk, image.length - offset);
                    var put = request.copy().header("Content-Range",
                            "bytes " + offset + "-" + (offset + count - 1) + "/" + image.length)
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(image,offset,count)).build();
                    assertEquals(204,http.send(put,discard).statusCode());
                }
                assertArrayEquals(image,davObject);
                var head = http.send(request.copy().method("HEAD",HttpRequest.BodyPublishers.noBody()).build(),discard);
                assertEquals(image.length,head.headers().firstValueAsLong("Content-Length").orElseThrow());
                var full = http.send(request.copy().GET().build(),HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200,full.statusCode());
                assertArrayEquals(image,full.body());
                var preview = http.send(request.copy().header("Range","bytes=0-65535").GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(206,preview.statusCode());
                assertArrayEquals(java.util.Arrays.copyOf(image,65536),preview.body());
            }
        } finally { davObject = null; }
    }

    @org.junit.jupiter.api.BeforeAll
    static void instances(@Autowired io.restfs.storage.StorageRegistry registry,
                          @Autowired tools.jackson.databind.ObjectMapper mapper,
                          @Autowired org.springframework.core.env.Environment env) {
        io.restfs.storage.TestStorage.install(registry, mapper, env);
    }

    @Test
    void davProxyAndRemoteWrites(@Autowired JdbcTemplate db,
            @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port) throws Exception {
        TestApps.seed(db,"dav-remote",true);
        db.update("UPDATE app SET webdav_mode='READ_WRITE' WHERE app_id='dav-remote'");
        String auth = "Basic " + java.util.Base64.getEncoder().encodeToString(
                ("dav-remote:" + TestApps.SECRET).getBytes(StandardCharsets.UTF_8));
        try (var http = HttpClient.newHttpClient()) {
            var base = "http://127.0.0.1:" + port + "/dav/";
            var s3 = HttpRequest.newBuilder(URI.create(base + "s3-test-bucket/dav-proxy?redirect=manual"))
                    .header("Authorization",auth);
            var full = http.send(s3.GET().build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,full.statusCode());
            assertTrue(full.headers().firstValue("Location").isEmpty());
            assertEquals("abc",full.body());
            var range = http.send(s3.header("Range","bytes=1-2").build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(206,range.statusCode());
            assertEquals("bc",range.body());
            var remote = HttpRequest.newBuilder(URI.create(base + "sftp-test-bucket/dav-" + java.util.UUID.randomUUID()))
                    .header("Authorization",auth);
            assertEquals(201,http.send(remote.PUT(HttpRequest.BodyPublishers.ofString("remote")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals("remote",http.send(remote.GET().build(),HttpResponse.BodyHandlers.ofString()).body());
            assertEquals(204,http.send(remote.DELETE().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test
    void actuatorReportsHttpAndBackendMetrics(@Autowired MeterRegistry meters, @Autowired org.springframework.jdbc.core.JdbcTemplate db,
            @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            TestApps.seed(db, "legacy", true);
            for (String backend : List.of("SFTP", "LOCAL", "S3")) {
                var bytes = meters.counter("restfs.upload.bytes", "storage", backend);
                double before = bytes.count();
                assertEquals(201, sendUpload(client, port, backend));
                assertEquals(before + 3, bytes.count());
                assertTrue(meters.get("restfs.storage.upload").tags("storage", backend, "error", "none")
                        .timer().count() > 0);
            }
            assertEquals(403, sendUpload(client, port, "invalid"));
            var uri = URI.create("http://127.0.0.1:" + port + "/actuator/metrics/restfs.storage.upload");
            var response = client.send(HttpRequest.newBuilder(uri).header("Authorization", TestApps.bearer("legacy")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("SFTP"));
            assertFalse(response.body().contains("private-name"));
            assertTrue(meters.get("http.server.requests").tags("uri", "/api/v1/files", "status", "201")
                    .timer().count() >= 3);
        }
    }

    @Test
    void fixedDefaultAndOmittedSpaceIgnoreDisplayOrder(@Autowired JdbcTemplate db,
            @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port) throws Exception {
        TestApps.seed(db, "s3-route", true);
        db.update("DELETE FROM app_space WHERE app_id='s3-route'");
        db.update("""
                INSERT INTO app_space (app_id,storage_id,bucket_name,space_code)
                VALUES ('s3-route','S3','test-bucket','media'),
                       ('s3-route','LOCAL','restfs','disk'),
                       ('s3-route','S3','other-bucket','default')
                """);
        try (var client = HttpClient.newHttpClient()) {
            for (String query : List.of("", "?space=default"))
                assertEquals(201, sendUpload(client, port, "s3-route", query));
        }
        assertEquals(2, db.queryForObject("""
                SELECT count(*) FROM file_object WHERE app_id='s3-route' AND storage_id='S3'
                AND bucket_name='other-bucket' AND status='READY'
                """, Integer.class));
    }

    private int sendUpload(HttpClient client, int port, String backend) throws Exception {
        return sendUpload(client, port, "legacy", backend.equals("LOCAL") ? "" : "?space=" + backend.toLowerCase() + "-test-bucket");
    }

    private int sendUpload(HttpClient client, int port, String appId, String query) throws Exception {
        String body = "--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"private-name\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\nabc\r\n--test--\r\n";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/files" + query)).header("Authorization", TestApps.bearer(appId))
                .header("Content-Type", "multipart/form-data; boundary=test")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void loadsAll(@Autowired StorageRegistry registry) {
        assertEquals("S3", registry.defaultStorageId());
        assertEquals(3, registry.ids().size());
    }

    @Test
    void routesEachRequest(@Autowired UploadService uploads, @Autowired FileService files,
                           @Autowired StorageRegistry registry) throws Exception {
        var content = new MockMultipartFile("file", "a.txt", "text/plain", "abc".getBytes());
        var local = uploads.simple(content, null, "LOCAL");
        assertTrue(files.find(local.getChecksum(), 3, null, null).isEmpty());
        var remote = uploads.simple(content, null, "SFTP");
        assertTrue(files.find(local.getChecksum(), 3, null, null).isEmpty());
        var cloud = uploads.simple(content, null, null);
        assertEquals("S3", cloud.getStorageId());
        assertTrue(registry.require("SFTP").browse(remote.location().bucket(),
                "app-legacy/" + remote.getObjectKey().substring(0, 2), null).items().stream()
                .anyMatch(entry -> entry.name().equals(remote.getObjectKey())));
        var direct = calls.stream().filter(line -> line.contains(cloud.getObjectKey())).toList();
        assertEquals(1, direct.size());
        assertTrue(direct.getFirst().startsWith("PUT /test-bucket/" + managed(cloud.getObjectKey())));
        for (var file : List.of(local, remote, cloud)) {
            var stored = files.find(local.getChecksum(), 3, null, file.getStorageId()).orElseThrow();
            assertEquals(file.getFileId(), stored.getFileId());
            var provider = registry.require(stored.getStorageId());
            try (var stream = provider.open(stored.location(), 0, 3)) {
                assertArrayEquals(content.getBytes(), stream.readAllBytes());
            }
            files.delete(stored.getFileId());
        }
        assertTrue(calls.stream().anyMatch(line -> line.startsWith("DELETE /test-bucket/" + managed(cloud.getObjectKey()))));
    }

    @Test
    void sftpThumbnail(@Autowired UploadService uploads, @Autowired FileService files,
                       @Autowired StorageRegistry registry, @Autowired io.restfs.image.ThumbnailService thumbnails)
            throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(200, 100,
                java.awt.image.BufferedImage.TYPE_INT_RGB), "gif", bytes);
        var file = uploads.simple(new MockMultipartFile("file", "photo.gif", "image/gif", bytes.toByteArray()),
                "other-bucket", "SFTP");
        var view = thumbnails.get(file, io.restfs.image.ThumbnailRequest.parse("small", null)).file();
        assertEquals("other-bucket", view.getBucketName());
        var provider = registry.require("SFTP");
        try (var input = provider.open(view.location(), 0, view.getFileSize())) {
            assertEquals(128, javax.imageio.ImageIO.read(input).getWidth());
        }
        int beforeDelete = removes.get();
        files.delete(file.getFileId());
        assertEquals(2, removes.get() - beforeDelete);
        assertTrue(provider.stat(view.location()).isEmpty());
    }

    @Test
    void sftpMultipart(@Autowired UploadService uploads, @Autowired FileService files,
                       @Autowired StorageRegistry registry) throws Exception {
        var request = new io.restfs.upload.UploadRequest("a.txt", "text/plain", 6L, 3, "other-bucket", "SFTP");
        var id = uploads.start(request).getUploadId();
        uploads.write(id, 2, new MockMultipartFile("file", "def".getBytes()));
        uploads.write(id, 1, new MockMultipartFile("file", "abc".getBytes()));
        var file = uploads.complete(id);
        assertEquals(DigestUtils.sha256Hex("abcdef"), file.getChecksum());
        var provider = registry.require("SFTP");
        try (var stream = provider.open(file.location(), 2, 3)) {
            assertArrayEquals("cde".getBytes(), stream.readAllBytes());
        }
        files.delete(file.getFileId());
        assertTrue(provider.stat(file.location()).isEmpty());
        var task = uploads.start(request);
        uploads.write(task.getUploadId(), 1, new MockMultipartFile("file", "abc".getBytes()));
        uploads.cancel(task.getUploadId());
        assertTrue(provider.stat(task.location()).isEmpty());
    }

    private static final int PART_SIZE = 5 * 1024 * 1024;
    private static final String MERGED = "x".repeat(PART_SIZE) + "end";
    private static volatile boolean shortRead;

    @Test
    void s3MultipartChecksumRunsAfterPublishAndRetries(@Autowired UploadService uploads,
            @Autowired FileService files, @Autowired ChecksumWorker worker, @Autowired JdbcTemplate db) {
        var request = new io.restfs.upload.UploadRequest("multi.bin", "application/octet-stream",
                (long) MERGED.length(), PART_SIZE, "other-bucket", "S3");
        var task = uploads.start(request);
        String id = task.getUploadId();
        uploads.write(id, 2, new MockMultipartFile("file", "end".getBytes()));
        uploads.write(id, 1, new MockMultipartFile("file", MERGED.substring(0, PART_SIZE).getBytes()));
        var published = uploads.complete(id);
        String hash = DigestUtils.sha256Hex(MERGED);
        String get = "GET /other-bucket/" + managed(published.getObjectKey());
        assertNull(published.getChecksum());
        assertTrue(files.find(hash, MERGED.length(), "other-bucket", "S3").isEmpty());
        assertFalse(calls.stream().anyMatch(line -> line.startsWith(get)));
        try {
            shortRead = true;
            worker.run();
            worker.run();
            assertEquals(1, calls.stream().filter(line -> line.startsWith(get)).count());
            assertNull(files.get(published.getFileId()).getChecksum());
        } finally {
            shortRead = false;
        }
        db.update("update file_object set checksum_due_at='2000-01-01' where id=?", published.getId());
        worker.run();
        assertEquals(hash, files.get(published.getFileId()).getChecksum());
        assertTrue(files.find(hash, MERGED.length(), "other-bucket", "S3").isPresent());
        worker.run();
        assertEquals(2, calls.stream().filter(line -> line.startsWith(get)).count());
        files.delete(published.getFileId());
    }

    @Test
    void strictS3UploadVerifiesBeforePublishAndRecoversFromShortRead(@Autowired UploadService uploads,
            @Autowired FileService files) {
        var hash = DigestUtils.sha256Hex(MERGED);
        var task = uploads.start(new io.restfs.upload.UploadRequest("strict.bin", null,
                (long) MERGED.length(), PART_SIZE, "other-bucket", "S3", hash));
        String id = task.getUploadId();
        uploads.write(id, 2, new MockMultipartFile("file", "end".getBytes()));
        try {
            shortRead = true;
            assertThrows(io.restfs.storage.StorageException.class, () -> uploads.write(id, 1,
                    new MockMultipartFile("file", MERGED.substring(0, PART_SIZE).getBytes())));
            assertNull(uploads.progress(id).fileId());
            assertEquals(io.restfs.upload.UploadStatus.RECOVERING, uploads.progress(id).status());
        } finally {
            shortRead = false;
        }
        var published = uploads.complete(id);
        assertEquals(hash, published.getChecksum());
        assertEquals(1, calls.stream().filter(line -> line.startsWith("POST /other-bucket/"
                + managed(task.getObjectKey()) + "?uploadId=")).count());
        files.delete(published.getFileId());
    }

    @Test
    void sdkRetryRestartsDigest(@Autowired UploadService uploads, @Autowired FileService files) {
        var data = new MockMultipartFile("file", "retry.jpg", "image/jpeg", "retry-body".getBytes());
        var file = uploads.simple(data, "other-bucket", "S3");
        assertEquals(DigestUtils.sha256Hex("retry-body"), file.getChecksum());
        assertEquals(2, calls.stream().filter(line -> line.startsWith("PUT /other-bucket/" + managed(file.getObjectKey()))
                && line.endsWith(" retry-body")).count());
        files.delete(file.getFileId());
    }

    private static final java.util.concurrent.atomic.AtomicInteger removes = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();

    @Test
    void twoMiBSftpImageDoesNotReadBack(@Autowired UploadService uploads, @Autowired FileService files) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        var picture = new java.awt.image.BufferedImage(2048, 1600, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var random = new java.util.Random(10);
        for (int y = 0; y < picture.getHeight(); y++) {
            for (int x = 0; x < picture.getWidth(); x++) picture.setRGB(x, y, random.nextInt());
        }
        javax.imageio.ImageIO.write(picture, "jpeg", bytes);
        var data = java.util.Arrays.copyOf(bytes.toByteArray(), 2 * 1024 * 1024);
        var image = new MockMultipartFile("file", "image.jpg", "image/jpeg", data);
        int before = reads.get();
        var file = uploads.simple(image, null, "SFTP");
        assertEquals(before, reads.get());
        assertEquals(DigestUtils.sha256Hex(data), file.getChecksum());
        int beforeDelete = removes.get();
        files.delete(file.getFileId());
        assertEquals(1, removes.get() - beforeDelete);
    }

    @Test
    void firstThumbnailPipelinesOriginalAndServesGeneratedBytes(@Autowired UploadService uploads,
            @Autowired FileService files, @Autowired io.restfs.api.FileController controller) throws Exception {
        var image = new java.awt.image.BufferedImage(2048, 1600, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var pixels = ((java.awt.image.DataBufferInt) image.getRaster().getDataBuffer()).getData();
        var random = new java.util.Random(10);
        for (int i = 0; i < pixels.length; i++) pixels[i] = random.nextInt();
        var jpeg = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", jpeg);
        var file = uploads.simple(new MockMultipartFile("file", "image.jpg", "image/jpeg", jpeg.toByteArray()),
                null, "SFTP");
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/");
        request.setParameter("thumbnail", "small");
        int before = reads.get();
        var cold = controller.content(file.getFileId(), request, false);
        int afterGeneration = reads.get();
        // About 61 pipelined 32 KiB packets, versus 241 synchronous 8 KiB reads previously.
        assertTrue(afterGeneration - before < 100, "Excessive SFTP reads: " + (afterGeneration - before));
        var first = new java.io.ByteArrayOutputStream();
        cold.getBody().writeTo(first);
        assertEquals(afterGeneration, reads.get(), "Just-generated bytes must not be fetched from SFTP");
        assertEquals(128, javax.imageio.ImageIO.read(new ByteArrayInputStream(first.toByteArray())).getWidth());
        var hit = controller.content(file.getFileId(), request, false);
        var cached = new java.io.ByteArrayOutputStream();
        hit.getBody().writeTo(cached);
        assertEquals(afterGeneration + 1, reads.get());
        assertArrayEquals(first.toByteArray(), cached.toByteArray());
        assertEquals(cold.getHeaders().getETag(), hit.getHeaders().getETag());
        files.delete(file.getFileId());
    }

    private static SshServer ssh;
    private static HttpServer server;
    private static final List<String> calls = new CopyOnWriteArrayList<>();
    private static final List<String> expectContinuePuts = new CopyOnWriteArrayList<>();

    @Test
    void customEndpointSendsLargePutWithoutExpectContinue(@Autowired UploadService uploads,
                                                         @Autowired FileService files) {
        var bytes = new byte[2_314_558];
        var source = new MockMultipartFile("file", "large.bin", "application/octet-stream", bytes);
        var file = uploads.simple(source, "test-bucket", "S3");
        try {
            String path = "/test-bucket/" + managed(file.getObjectKey());
            assertTrue(calls.stream().anyMatch(line -> line.startsWith("PUT " + path) && line.endsWith("(large)")));
            assertFalse(expectContinuePuts.contains(path));
            assertEquals(DigestUtils.sha256Hex(bytes), file.getChecksum());
        } finally {
            files.delete(file.getFileId());
        }
    }

    @DynamicPropertySource
    static void endpoint(DynamicPropertyRegistry properties) throws IOException {
        ssh = SshServer.setUpDefaultServer();
        ssh.setHost("127.0.0.1");
        ssh.setPort(0);
        var keys = new SimpleGeneratorHostKeyProvider();
        ssh.setKeyPairProvider(keys);
        ssh.setPasswordAuthenticator((user, password, session) -> user.equals("test") && password.equals("mock"));
        var testRoot = Files.createDirectories(java.nio.file.Path.of("target").toAbsolutePath());
        ssh.setFileSystemFactory(new VirtualFileSystemFactory(Files.createTempDirectory(testRoot, "restfs-sftp")));
        var subsystem = new SftpSubsystemFactory.Builder().build();
        subsystem.addSftpEventListener(new org.apache.sshd.sftp.server.SftpEventListener() {
            @Override
            public void received(org.apache.sshd.server.session.ServerSession session, int type, int id) {
                if (type == org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_REMOVE) removes.incrementAndGet();
                if (type == org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READ) reads.incrementAndGet();
            }
        });
        ssh.setSubsystemFactories(List.of(subsystem));
        ssh.start();
        properties.add("sftp.port", ssh::getPort);
        properties.add("sftp.fingerprint", () -> KeyUtils.getFingerPrint(keys.loadKeys(null).iterator().next().getPublic()));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var uri = exchange.getRequestURI();
                String method = exchange.getRequestMethod();
                String query = uri.getQuery() == null ? "" : uri.getQuery();
                if (uri.getPath().equals("/test-bucket/raidrive.png")) {
                    var headers = exchange.getResponseHeaders();
                    headers.set("ETag", "\"dav-version\"");
                    if (method.equals("PUT")) {
                        davObject = exchange.getRequestBody().readAllBytes();
                        exchange.sendResponseHeaders(200,-1);
                    } else if (method.equals("HEAD")) {
                        headers.set("Content-Length", Integer.toString(davObject.length));
                        exchange.sendResponseHeaders(200,-1);
                    } else {
                        String range = exchange.getRequestHeaders().getFirst("Range");
                        String[] bounds = range.substring(6).split("-");
                        int offset = Integer.parseInt(bounds[0]);
                        int count = Integer.parseInt(bounds[1]) + 1 - offset;
                        headers.set("Content-Range","bytes " + range.substring(6) + "/" + davObject.length);
                        exchange.sendResponseHeaders(206,count);
                        exchange.getResponseBody().write(davObject,offset,count);
                    }
                    return;
                }
                if ("PUT".equals(method) && "100-continue".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Expect"))) {
                    expectContinuePuts.add(uri.getPath());
                }
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean multipartObject = uri.getPath().matches("/other-bucket/app-legacy/[a-f0-9]{32}[.]bin");
                calls.add(method + " " + uri + " " + (request.length() > 1024 ? "(large)" : request));
                if (uri.getPath().equals("/test-bucket/disconnected-part") && calls.stream()
                        .filter(line -> line.startsWith("PUT /test-bucket/disconnected-part?")).count() == 1) {
                    return; // Drop connection after consuming the part, before sending a response.
                }
                String body = "";
                int code = 200;
                var headers = exchange.getResponseHeaders();
                headers.set("Content-Type", "application/xml");
                if (method.equals("GET") && query.contains("list-type=2")) {
                    if (query.contains("prefix=restricted.thumb-")) {
                        code = 403;
                        body = "<Error><Code>AccessDenied</Code></Error>";
                    } else {
                        body = "<ListBucketResult><IsTruncated>false</IsTruncated>"
                                + (davObject == null ? "" : "<Contents><Key>raidrive.png</Key><Size>" + davObject.length + "</Size></Contents>")
                                + (query.matches(".*(^|&)prefix=(&.*|$)") ? "<Contents><Key>dav-proxy</Key><Size>3</Size></Contents>" : "")
                                + (query.contains("prefix=" + managed(PARTIAL) + ".thumb-") ? "<Contents><Key>" + managed(PARTIAL) + ".thumb-128.jpg</Key></Contents>"
                                    : query.contains("prefix=photo.thumb-")
                                    ? "<Contents><Key>photo.thumb-128.jpg</Key></Contents>"
                                    + "<Contents><Key>photo.thumb-128.jpg.tmp</Key></Contents>" : "")
                                + "</ListBucketResult>";
                    }
                } else if (method.equals("POST") && query.contains("delete")) {
                    if (request.contains("<Key>lost-delete-")) return;
                    body = request.contains("<Key>" + managed(PARTIAL) + "</Key>")
                            ? "<DeleteResult><Error><Key>partial</Key><Code>AccessDenied</Code></Error></DeleteResult>"
                            : "<DeleteResult/>";
                } else if (query.contains("location")) {
                    body = "<LocationConstraint>us-east-1</LocationConstraint>";
                } else if (method.equals("POST") && query.contains("uploads")) {
                    body = "<InitiateMultipartUploadResult><Bucket>test-bucket</Bucket><Key>obj</Key>"
                            + "<UploadId>backend-id</UploadId></InitiateMultipartUploadResult>";
                } else if (method.equals("PUT") && uri.getPath().endsWith("/523afd3e0874468d91e11d3180aebb19.png")) {
                    if (!"*".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) code = 400;
                    else if ("def".equals(request)) code = 412;
                    else headers.set("ETag", "direct");
                } else if (method.equals("PUT")) {
                    if (request.equals("retry-body") && calls.stream()
                            .filter(line -> line.startsWith("PUT " + uri)).count() == 1) {
                        code = 503;
                        body = "<Error><Code>SlowDown</Code></Error>";
                    } else headers.set("ETag", "\"part-etag\"");
                } else if (method.equals("POST")) {
                    body = "<CompleteMultipartUploadResult><Location>http://localhost/test-bucket/obj</Location>"
                            + "<Bucket>test-bucket</Bucket><Key>obj</Key><ETag>final-etag</ETag></CompleteMultipartUploadResult>";
                } else if (method.equals("HEAD")) {
                    if (uri.getPath().endsWith("absent") || (uri.getPath().matches(".*/[a-f0-9]{32}[.]bin")
                            && calls.stream().noneMatch(line -> line.startsWith("POST " + uri.getPath() + "?uploadId=")))) code = 404;
                    else {
                        headers.set("ETag", "\"final-etag\"");
                        headers.set("Content-Length", multipartObject ? Integer.toString(MERGED.length()) : "3");
                        headers.set("Last-Modified", "Tue, 15 Dec 2026 00:00:00 GMT");
                    }
                } else if (method.equals("GET")) {
                    headers.set("Content-Type", "application/octet-stream");
                    String range = exchange.getRequestHeaders().getFirst("Range");
                    if (uri.getPath().endsWith("/dav-proxy") && range != null) {
                        headers.set("ETag","\"final-etag\"");
                        headers.set("Content-Range","bytes " + range.substring(6) + "/3");
                        code = 206;
                        body = range.equals("bytes=1-2") ? "bc" : "abc";
                    } else if (uri.getPath().endsWith("/ranges") && range != null) {
                        calls.add(range);
                        code = 206;
                        headers.set("Content-Range", "bytes " + range.substring(6) + "/6");
                        body = switch (range) {
                            case "bytes=0-0" -> "a";
                            case "bytes=4-5" -> "ef";
                            default -> "unexpected";
                        };
                    } else body = multipartObject && !shortRead ? MERGED : "abc";
                } else if (method.equals("DELETE")) {
                    if (uri.getPath().startsWith("/test-bucket/lost-delete")) return;
                    code = 204;
                } else code = 400;
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        properties.add("s3.endpoint", () -> "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterAll
    static void shutdown() throws IOException {
        if (ssh != null) ssh.stop(true);
        if (server != null) server.stop(0);
    }

    @Test
    void retryInterruptedManagedDeleteWithBatch(@Autowired StorageRegistry registry) {
        var storage = registry.require("S3");
        int start = calls.size();
        storage.delete(new ObjectKey("test-bucket", "lost-delete"));
        assertTrue(calls.get(start).startsWith("DELETE /test-bucket/lost-delete "));
        assertTrue(calls.getLast().contains("<Key>lost-delete</Key>"));
    }

    @Test
    void ambiguousDeleteRequiresConfirmedAbsence(@Autowired StorageRegistry registry) {
        var storage = registry.require("S3");
        storage.delete(new ObjectKey("test-bucket", "lost-delete-absent"));
        assertTrue(calls.getLast().startsWith("HEAD /test-bucket/lost-delete-absent "));
        assertThrows(io.restfs.storage.StorageException.class,
                () -> storage.delete(new ObjectKey("test-bucket", "lost-delete-present")));
        assertTrue(calls.getLast().startsWith("HEAD /test-bucket/lost-delete-present "));
    }

    @Test
    void s3ImageWithNoThumbnailsOnlyDeletesOriginal(@Autowired UploadService uploads, @Autowired FileService files) {
        var file = uploads.simple(new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[]{1}),
                "test-bucket", "S3");
        int start = calls.size();
        files.delete(file.getFileId());
        var requests = calls.subList(start, calls.size());
        assertEquals(2, requests.size(), requests.toString());
        assertTrue(java.net.URLDecoder.decode(requests.getFirst(), StandardCharsets.UTF_8).contains("prefix=" + managed(file.getObjectKey()) + ".thumb-"));
        assertTrue(requests.getLast().startsWith("DELETE /test-bucket/" + managed(file.getObjectKey()) + " "));
    }

    @Test
    void directWritesRespectConflicts(@Autowired StorageRegistry registry) throws Exception {
        var dest = new io.restfs.storage.StorageBrowser.Destination("other-bucket", "", "523afd3e0874468d91e11d3180aebb19.png");
        var sftp = registry.require("SFTP");
        assertTrue(sftp.createFile(dest, new java.io.ByteArrayInputStream("abc".getBytes()), 3, "text/plain"));
        assertFalse(sftp.createFile(dest, new java.io.ByteArrayInputStream("def".getBytes()), 3, "text/plain"));
        var key = new ObjectKey(dest.bucket(), "external", dest.path());
        try (var in = sftp.open(key, 0, 3)) { assertEquals("abc", new String(in.readAllBytes())); }
        sftp.delete(key);
        var s3 = registry.require("S3");
        assertTrue(s3.createFile(dest, new java.io.ByteArrayInputStream("abc".getBytes()), 3, "text/plain"));
        assertFalse(s3.createFile(dest, new java.io.ByteArrayInputStream("def".getBytes()), 3, "text/plain"));
    }

    @Test
    void s3BatchOnlyDeletesKnownExistingVariants(@Autowired StorageRegistry registry) {
        var provider = registry.require("S3");
        int start = calls.size();
        provider.deleteWithVariants(new ObjectKey("test-bucket", "photo"),
                java.util.Set.of("photo.thumb-128.jpg", "photo.thumb-320.png"));
        assertEquals(2, calls.size() - start);
        String batch = calls.getLast();
        assertTrue(batch.contains("<Key>photo</Key>"), batch);
        assertTrue(batch.contains("<Key>photo.thumb-128.jpg</Key>"));
        assertFalse(batch.contains(".tmp"));
        assertFalse(batch.contains("320.png"));
    }

    @Test
    void s3WithoutListingStillUsesOneBatch(@Autowired StorageRegistry registry) {
        var provider = registry.require("S3");
        int start = calls.size();
        provider.deleteWithVariants(new ObjectKey("test-bucket", "restricted"),
                java.util.Set.of("restricted.thumb-128.jpg"));
        assertEquals(2, calls.size() - start);
        assertTrue(calls.getLast().contains("<Key>restricted.thumb-128.jpg</Key>"));
    }

    @Test
    void s3PartialBatchFailureKeepsDeletionPending(@Autowired UploadService uploads, @Autowired FileService files,
                                                   @Autowired JdbcTemplate db) {
        var file = uploads.simple(new MockMultipartFile("file", "b.jpg", "image/jpeg", new byte[]{1}),
                "test-bucket", "S3");
        db.update("update file_object set object_key=? where id=?", PARTIAL, file.getId());
        try {
            assertThrows(io.restfs.storage.StorageException.class, () -> files.delete(file.getFileId()));
            assertEquals("DELETING", db.queryForObject("select status from file_object where id=?",
                    String.class, file.getId()));
        } finally {
            db.update("update file_object set object_key=? where id=?", file.getObjectKey(), file.getId());
            files.delete(file.getFileId());
        }
    }

    @Test
    void sdkRequestsAgainstLocalS3Stub(@Autowired StorageRegistry registry) throws Exception {
        var provider = registry.require("S3");
        var key = new ObjectKey("test-bucket", "obj");
        var derived = io.restfs.image.ThumbnailSize.LARGE.key(key, io.restfs.image.ImageFormat.PNG);
        provider.put(derived, "image/png", new byte[]{1, 2, 3});
        assertTrue(calls.stream().anyMatch(line -> line.startsWith("PUT /test-bucket/" + derived.key())));
        assertTrue(provider.stat(new ObjectKey("test-bucket", "absent")).isEmpty());
        String id = provider.initiate(key, "text/plain");
        assertEquals("backend-id", id);
        String etag = provider.writePart(key, id, 1, 0, () -> new ByteArrayInputStream("abc".getBytes()), 3);
        assertEquals("\"part-etag\"", etag);
        provider.complete(key, id, List.of(new StorageProvider.Part(1, etag, 3)));
        assertEquals(new StorageProvider.Metadata("final-etag", 3, "application/xml"), provider.stat(key).orElseThrow());
        try (var input = provider.open(key, 0, 3)) {
            assertArrayEquals("abc".getBytes(), input.readAllBytes());
        }
        provider.abort(key, id);
        provider.delete(key);
        assertTrue(calls.stream().anyMatch(line -> line.startsWith("PUT /test-bucket/obj")
                && line.contains("uploadId=backend-id") && line.endsWith(" abc")));
        assertTrue(calls.stream().anyMatch(line -> line.startsWith("POST ") && line.contains("part-etag")));
        assertEquals(2, calls.stream().filter(line -> line.startsWith("DELETE /test-bucket/obj")).count());
    }

    @Test
    void disconnectedPartReplaysFullBody(@Autowired StorageRegistry registry) {
        var provider = registry.require("S3");
        var key = new ObjectKey("test-bucket", "disconnected-part");
        byte[] bytes = "complete-part".getBytes(StandardCharsets.UTF_8);
        assertEquals("\"part-etag\"", provider.writePart(key, "backend-id", 2, 3,
                () -> new ByteArrayInputStream(bytes), bytes.length));
        var attempts = calls.stream().filter(line -> line.startsWith("PUT /test-bucket/disconnected-part?")).toList();
        assertEquals(2, attempts.size());
        assertTrue(attempts.stream().allMatch(line -> line.contains("partNumber=2") && line.endsWith(" complete-part")));
    }

    @Test
    void multipartFetchesOnlyRequestedBytes(@Autowired io.restfs.access.FileAccessHandler handler) throws Exception {
        var file = new io.restfs.file.FileObject();
        file.setStorageId("S3");
        file.setFileSize(6L);
        file.setObjectKey("ranges");
        file.setBucketName("other-bucket");
        file.setEtag("test-etag");
        file.setContentType("text/plain");
        file.setCreatedAt(java.time.LocalDateTime.now());
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/");
        request.addHeader("Range", "bytes=0-0,4-5");
        var response = handler.read(request, file, false, false);
        var output = new java.io.ByteArrayOutputStream();
        response.getBody().writeTo(output);
        String body = output.toString(StandardCharsets.US_ASCII);
        assertTrue(body.contains("bytes 0-0/6\r\n\r\na\r\n"));
        assertTrue(body.contains("bytes 4-5/6\r\n\r\nef\r\n"));
        assertEquals(2, calls.stream().filter(line -> line.startsWith("GET /other-bucket/ranges")).count());
        assertTrue(calls.containsAll(List.of("bytes=0-0", "bytes=4-5")));
    }
}
