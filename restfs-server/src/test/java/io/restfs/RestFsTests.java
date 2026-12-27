package io.restfs;

import io.restfs.storage.ObjectKey;

import java.net.URI;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import java.nio.file.*;
import java.util.concurrent.*;
import io.restfs.upload.*;
import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@org.springframework.test.context.ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "restfs.auth.master-key=" + TestApps.MASTER,
        "spring.datasource.url=jdbc:h2:mem:restfs;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "file.access-url=http://localhost:7378", "file.bucket=restfs", "file.buckets=atlas,imtp", "file.root=target/test-objects"
})
class RestFsTests {
    @Autowired ObjectMapper json;
    MockMvc mvc;

    @BeforeEach
    void setup(@Autowired WebApplicationContext context, @Autowired io.restfs.auth.AppAuthFilter filter) throws Exception {
        TestApps.seed(db, "legacy");
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter)
                .defaultRequest(get("/").header("Authorization", TestApps.bearer("legacy"))).build();
    }

    @Test
    void registrationDisabledWithoutAdminToken() throws Exception {
        mvc.perform(post("/api/v1/admin/apps").contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
    }

    private JsonNode postJson(String path, String body, int expected) throws Exception {
        var result = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray());
    }


    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @Autowired UploadService uploads;
    @Autowired UploadCleanupJob cleanup;
    @Autowired UploadRecoveryJob recovery;
    @Autowired UploadRetentionJob retention;
    @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port;
    @Autowired JdbcTemplate db;

    private static final String FILES = "/api/v1/files";
    private static final String UPLOADS = "/api/v1/uploads";

    private JsonNode upload(String data) throws Exception {
        var response = mvc.perform(multipart(FILES).file(
                new MockMultipartFile("file", "example.txt", "text/plain", data.getBytes())))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }

    private String uploadImage(byte[] data, String type) throws Exception {
        var response = mvc.perform(multipart(FILES).file(new MockMultipartFile("file", "photo", type, data))
                        .param("space", "local-imtp"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.width").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.height").doesNotHaveJsonPath()).andReturn().getResponse();
        return FILES + "/" + json.readTree(response.getContentAsByteArray()).path("id").asString();
    }

    private byte[] fetch(String url) throws Exception {
        var result = mvc.perform(get(url)).andExpect(request().asyncStarted()).andReturn();
        return mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
    }

    @Test
    void thumbnailsShareContentRouteAndLifecycle() throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(640, 320, BufferedImage.TYPE_INT_ARGB), "png", bytes);
        String path = uploadImage(bytes.toByteArray(), "image/png");
        mvc.perform(get(path)).andExpect(jsonPath("$.width").doesNotHaveJsonPath()).andExpect(jsonPath("$.height").doesNotHaveJsonPath());
        String original = path + "/content";
        String small = original + "?thumbnail=small";
        String key = db.queryForObject("select object_key from file_object where file_id=?", String.class,
                path.substring(FILES.length() + 1));
        var cached = Path.of("target/test-objects/imtp/app-legacy", key.substring(0, 2), key.substring(2, 4), key + ".thumb-128.png");
        assertFalse(Files.exists(cached));
        byte[] thumbnail = fetch(small);
        assertArrayEquals(thumbnail, Files.readAllBytes(cached));
        var image = ImageIO.read(new ByteArrayInputStream(thumbnail));
        assertEquals(128, image.getWidth());
        assertEquals(64, image.getHeight());
        assertEquals(0, image.getRGB(0, 0));
        assertArrayEquals(bytes.toByteArray(), fetch(original));
        String tag = mvc.perform(head(small)).andExpect(status().isOk()).andExpect(content().contentType("image/png"))
                .andExpect(header().longValue("Content-Length", thumbnail.length)).andReturn().getResponse().getHeader("ETag");
        mvc.perform(get(small).header("If-None-Match", tag)).andExpect(status().isNotModified());
        mvc.perform(head(original)).andExpect(header().string("ETag", org.hamcrest.Matchers.not(tag)));
        var range = mvc.perform(get(small).header("Range", "bytes=0-3")).andReturn();
        mvc.perform(asyncDispatch(range)).andExpect(status().isPartialContent())
                .andExpect(content().bytes(java.util.Arrays.copyOf(thumbnail, 4)));
        mvc.perform(get(original + "?thumbnail=bad")).andExpect(status().isBadRequest());
        mvc.perform(get(small + "&thumbnail=large")).andExpect(status().isBadRequest());

        var link = postJson(path + "/signed-urls", "{\"expiresIn\":60}", 201);
        String url = URI.create(link.path("url").asString()).getPath();
        assertArrayEquals(thumbnail, fetch(url + "?thumbnail=SMALL"));
        link = postJson(path + "/signed-urls", "{\"expiresIn\":60,\"thumbnail\":\"small\"}", 201);
        URI scoped = URI.create(link.path("url").asString());
        assertArrayEquals(thumbnail, fetch(scoped.getPath() + "?" + scoped.getQuery()));
        mvc.perform(get(scoped.getPath())).andExpect(status().isForbidden());
        mvc.perform(get(scoped.getPath() + "?thumbnail=large")).andExpect(status().isForbidden());
        Path unrelated = cached.resolveSibling(cached.getFileName() + ".tmp");
        Files.writeString(unrelated, "keep");
        try {
            mvc.perform(delete(path)).andExpect(status().isNoContent());
            assertFalse(Files.exists(cached));
            assertTrue(Files.exists(unrelated));
        } finally {
            Files.deleteIfExists(unrelated);
        }
        mvc.perform(get(small)).andExpect(status().isNotFound());
        mvc.perform(get(FILES + "/" + upload("text").path("id").asString() + "/content?thumbnail=small"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void firstThumbnailRequestHonorsByteRanges() throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(640, 320, BufferedImage.TYPE_INT_RGB), "png", bytes);
        String path = uploadImage(bytes.toByteArray(), "image/png");
        var url = path + "/content?thumbnail=small";
        var first = mvc.perform(get(url).header("Range", "bytes=1-5")).andReturn();
        var response = mvc.perform(asyncDispatch(first)).andExpect(status().isPartialContent())
                .andReturn().getResponse();
        byte[] full = fetch(url);
        assertArrayEquals(java.util.Arrays.copyOfRange(full, 1, 6), response.getContentAsByteArray());
        assertEquals("bytes 1-5/" + full.length, response.getHeader("Content-Range"));
        mvc.perform(delete(path)).andExpect(status().isNoContent());
    }

    @Test
    void outputFormatsShareOnlyEquivalentCacheEntries() throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(200, 100, BufferedImage.TYPE_INT_ARGB), "png", bytes);
        String path = uploadImage(bytes.toByteArray(), "image/jpeg");
        String original = path + "/content";
        String small = original + "?thumbnail=small";
        assertArrayEquals(fetch(small), fetch(small + "&format=PNG"));
        var tags = new java.util.HashSet<String>();
        for (var format : io.restfs.image.ImageFormat.values()) {
            String url = small + "&format=" + format.name();
            var response = mvc.perform(head(url)).andExpect(status().isOk())
                    .andExpect(content().contentType(format.contentType)).andReturn().getResponse();
            assertTrue(tags.add(response.getHeader("ETag")));
            byte[] encoded = fetch(url);
            assertArrayEquals(encoded, fetch(small + "&format=" + format.extension));
            try (var stream = ImageIO.createImageInputStream(new ByteArrayInputStream(encoded))) {
                var reader = ImageIO.getImageReaders(stream).next();
                try {
                    assertEquals(format, io.restfs.image.ImageFormat.parse(reader.getFormatName()));
                    reader.setInput(stream);
                    var result = reader.read(0);
                    assertEquals(128, result.getWidth());
                    assertEquals(64, result.getHeight());
                    if (!result.getColorModel().hasAlpha() && format != io.restfs.image.ImageFormat.GIF) {
                        assertEquals(0xffffffff, result.getRGB(0, 0));
                    }
                } finally {
                    reader.dispose();
                }
            }
        }
        assertArrayEquals(fetch(small + "&format=tiff"), fetch(small + "&format=tif"));
        for (String url : new String[]{original + "?format=jpg", small + "&format=webp",
                small + "&format=", small + "&format=png&format=jpeg"}) {
            mvc.perform(get(url)).andExpect(status().isBadRequest());
        }
        postJson(path + "/signed-urls", "{\"expiresIn\":60,\"format\":\"jpg\"}", 400);
        var link = postJson(path + "/signed-urls",
                "{\"expiresIn\":60,\"thumbnail\":\"small\",\"format\":\"jpeg\"}", 201);
        URI signed = URI.create(link.path("url").asString());
        assertArrayEquals(fetch(small + "&format=jpg"), fetch(signed.getPath() + "?" + signed.getQuery()));
        mvc.perform(get(signed.getPath() + "?thumbnail=small")).andExpect(status().isForbidden());
        mvc.perform(get(signed.getPath() + "?thumbnail=small&format=png")).andExpect(status().isForbidden());
        assertArrayEquals(bytes.toByteArray(), fetch(original));
        String key = db.queryForObject("select object_key from file_object where file_id=?", String.class,
                path.substring(FILES.length() + 1));
        var dir = Path.of("target/test-objects/imtp/app-legacy", key.substring(0, 2), key.substring(2, 4));
        mvc.perform(delete(path)).andExpect(status().isNoContent());
        try (var entries = Files.newDirectoryStream(dir, key + ".thumb-*")) {
            assertFalse(entries.iterator().hasNext());
        }
    }

    @Test
    void defaultUsesActualImageFormat() throws Exception {
        for (var format : io.restfs.image.ImageFormat.values()) {
            var bytes = new ByteArrayOutputStream();
            var type = format == io.restfs.image.ImageFormat.WBMP ? BufferedImage.TYPE_BYTE_BINARY
                    : BufferedImage.TYPE_INT_RGB;
            assertTrue(ImageIO.write(new BufferedImage(64, 32, type), format.name(), bytes));
            String path = uploadImage(bytes.toByteArray(), "application/octet-stream");
            String expected = format == io.restfs.image.ImageFormat.GIF ? "image/png" : format.contentType;
            mvc.perform(head(path + "/content?thumbnail=large")).andExpect(status().isOk())
                    .andExpect(content().contentType(expected));
            mvc.perform(delete(path)).andExpect(status().isNoContent());
        }
    }

    @Test
    void jpegOrientationAppliesToThumbnailWithoutUpscaling() throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(30, 10, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
        byte[] jpeg = bytes.toByteArray();
        bytes.reset();
        bytes.write(jpeg, 0, 2);
        bytes.write(java.util.HexFormat.of().parseHex("ffe1002245786966000049492a0008000000010012010300010000000600000000000000"));
        bytes.write(jpeg, 2, jpeg.length - 2);
        String path = uploadImage(bytes.toByteArray(), "application/octet-stream");
        var image = ImageIO.read(new ByteArrayInputStream(fetch(path + "/content?thumbnail=medium")));
        assertEquals(10, image.getWidth());
        assertEquals(30, image.getHeight());
        mvc.perform(delete(path)).andExpect(status().isNoContent());
    }

    @Test
    void simpleUploadStreamsOnceAndDoesNotCreateMultipartRecords() {
        int sessions = db.queryForObject("select count(*) from upload_session", Integer.class);
        int parts = db.queryForObject("select count(*) from upload_part", Integer.class);
        var bytes = new byte[2 * 1024 * 1024];
        new java.util.Random(21).nextBytes(bytes);
        var source = new MockMultipartFile("file", "simple.jpg", "image/jpeg", bytes) {
            int opens;
            @Override
            public java.io.InputStream getInputStream() throws java.io.IOException {
                assertEquals(1, ++opens);
                return super.getInputStream();
            }
        };
        var file = uploads.simple(source, null, null);
        assertEquals(DigestUtils.sha256Hex(bytes), file.getChecksum());
        assertEquals(sessions, db.queryForObject("select count(*) from upload_session", Integer.class));
        assertEquals(parts, db.queryForObject("select count(*) from upload_part", Integer.class));
    }

    @Test
    void shortSimpleUploadCleansTemporaryObject() {
        var bytes = meters.counter("restfs.upload.bytes", "storage", "LOCAL");
        double before = bytes.count();
        var source = new MockMultipartFile("file", "truncated.bin", "application/octet-stream", new byte[3]) {
            @Override public long getSize() { return 5; }
        };
        assertThrows(io.restfs.storage.StorageException.class, () -> uploads.simple(source, null, null));
        assertEquals(before, bytes.count());
        assertTrue(meters.get("restfs.storage.upload").tags("storage", "LOCAL", "error", "StorageException")
                .timer().count() > 0);
        assertEquals(0, db.queryForObject("select count(*) from file_object where original_name='truncated.bin'", Integer.class));
    }

    @Test
    void failedDirectPublishRemovesFinalObject() throws Exception {
        var root = Path.of("target/test-objects/imtp");
        Files.createDirectories(root);
        long before;
        try (var paths = Files.walk(root)) {
            before = paths.filter(Files::isRegularFile).count();
        }
        db.execute("ALTER TABLE file_object ADD CONSTRAINT fail_direct CHECK (original_name <> 'fail-direct' OR status <> 'READY')");
        try {
            var file = new MockMultipartFile("file", "fail-direct", "text/plain", "abc".getBytes());
            assertThrows(org.springframework.dao.DataAccessException.class, () -> uploads.simple(file, "imtp", null));
            assertEquals(0, db.queryForObject("select count(*) from file_object where original_name='fail-direct'", Integer.class));
            try (var paths = Files.walk(root)) {
                assertEquals(before, paths.filter(Files::isRegularFile).count());
            }
        } finally {
            db.execute("ALTER TABLE file_object DROP CONSTRAINT fail_direct");
        }
    }

    @Test
    void abandonedSimpleUploadIsHiddenAndRecovered(@Autowired io.restfs.file.FileService files) throws Exception {
        var key = new io.restfs.storage.ObjectKey("imtp", io.restfs.support.SecureRandomUtils.newObjectKey());
        var row = files.begin("LOCAL", key, "abandoned", "text/plain", 3);
        var dir = Path.of("target/test-objects/imtp/app-legacy", key.key().substring(0, 2), key.key().substring(2, 4));
        Files.createDirectories(dir);
        var temp = Files.writeString(dir.resolve(key.key() + ".upload"), "abc");
        mvc.perform(get(FILES + "/" + row.getFileId())).andExpect(status().isNotFound());
        cleanup.run();
        assertTrue(Files.exists(temp));
        db.update("update file_object set updated_at='2000-01-01' where id=?", row.getId());
        cleanup.run();
        assertFalse(Files.exists(temp));
        assertEquals(0, db.queryForObject("select count(*) from file_object where id=?", Integer.class, row.getId()));
    }

    @Test
    void storageSelection() throws Exception {
        mvc.perform(get("/api/v1/storages")).andExpect(status().isOk())
                .andExpect(jsonPath("$.defaultSpace").value("default"))
                .andExpect(jsonPath("$.spaces[0]").value("default"));
        for (String type : java.util.List.of("S3", "SFTP", "unknown")) {
            mvc.perform(multipart(FILES).file(new MockMultipartFile("file", "a", "text/plain", "x".getBytes()))
                    .param("storageId", type)).andExpect(status().isBadRequest());
            postJson(UPLOADS, """
                    {"storageId":"%s","filename":"a.txt","totalSize":5,"partSize":3}
                    """.formatted(type), 400);
        }
        var task = postJson(UPLOADS, """
                {"space":"default","filename":"a.txt","totalSize":5,"partSize":3}
                """, 201);
        assertEquals("default", task.path("space").asString());
        mvc.perform(multipart(FILES).file(new MockMultipartFile("file", "a", "text/plain", "x".getBytes()))
                .param("space", "default")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.space").value("default"));
    }

    private String start() throws Exception {
        return postJson(UPLOADS, """
                {"filename":"a.txt","totalSize":5,"partSize":3}
                """, 201).path("uploadId").asString();
    }

    private UploadService.Progress awaitStatus(String id, UploadStatus expected) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var progress = uploads.progress(id);
        while (progress.status() != expected && System.nanoTime() < until) {
            Thread.sleep(20);
            progress = uploads.progress(id);
        }
        assertEquals(expected, progress.status(), progress.toString());
        return progress;
    }

    private void part(String id, int number, String content, int expected) throws Exception {
        mvc.perform(multipart(HttpMethod.PUT, UPLOADS + "/" + id + "/parts/" + number)
                        .file("file", content.getBytes())).andExpect(status().is(expected));
    }

    private void download(String path, String range, int statusCode, String body) throws Exception {
        var req = get(path);
        if (range != null) req.header("Range", range);
        var result = mvc.perform(req).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().is(statusCode)).andExpect(content().string(body));
    }

    @Test
    void enumValuesKeepDatabaseAndHttpContracts() throws Exception {
        String id = start();
        part(id, 1, "abc", 200);
        mvc.perform(get(UPLOADS + "/" + id)).andExpect(jsonPath("$.status").value("UPLOADING"));
        var conflict = postJson(UPLOADS + "/" + id + "/complete", "{}", 409);
        assertEquals("CONFLICT", conflict.path("code").asString());
        part(id, 2, "de", 200);
        awaitStatus(id, UploadStatus.COMPLETED);
        var row = db.queryForMap("""
                select f.status file_status, f.storage_id, f.checksum_algorithm,
                       p.status part_status, s.status upload_status
                from upload_session s join file_object f on f.id=s.file_object_id
                join upload_part p on p.task_id=s.id where s.upload_id=? and p.part_number=1
                """, id);
        assertEquals("READY", row.get("file_status"));
        assertEquals("READY", row.get("part_status"));
        assertEquals("COMPLETED", row.get("upload_status"));
        assertEquals("LOCAL", row.get("storage_id"));
        assertEquals("SHA-256", row.get("checksum_algorithm"));
        mvc.perform(get(FILES + "/" + uploads.progress(id).fileId()))
                .andExpect(jsonPath("$.checksumAlgorithm").value("SHA-256"));
    }

    @Test
    void managedNamesUseSafeExtensions() {
        assertTrue(ObjectKey.generate("archive.tar.gz", "application/gzip").endsWith(".tar.gz"));
        assertTrue(ObjectKey.generate("旅行.JPG", "image/jpeg").endsWith(".JPG"));
        assertTrue(ObjectKey.generate("photo", "image/png").endsWith(".png"));
        assertTrue(ObjectKey.generate("file", "application/octet-stream").matches("[a-f0-9]{32}"));
    }

    @Test
    void publicIdsAreIndependentOfDatabaseKeys() throws Exception {
        String uploadId = start();
        assertTrue(uploadId.matches("[A-Za-z0-9_-]{22}"));
        part(uploadId, 1, "abc", 200);
        part(uploadId, 2, "de", 200);
        String fileId = awaitStatus(uploadId, UploadStatus.COMPLETED).fileId();
        assertTrue(fileId.matches("[A-Za-z0-9_-]{22}"));
        assertNotEquals(uploadId, fileId);
        var row = db.queryForMap("""
                select s.id as task_pk, f.id as file_pk, f.object_key, p.lease_id
                from upload_session s join file_object f on s.file_object_id=f.id
                join upload_part p on p.task_id=s.id
                where s.upload_id=? and f.file_id=? and p.part_number=1
                """, uploadId, fileId);
        assertInstanceOf(Long.class, row.get("task_pk"));
        assertInstanceOf(Long.class, row.get("file_pk"));
        assertTrue(row.get("object_key").toString().matches("[0-9a-f]{32}[.]txt"));
        assertTrue(row.get("lease_id").toString().matches("[A-Za-z0-9_-]{22}"));
        mvc.perform(get(UPLOADS + "/" + row.get("task_pk"))).andExpect(status().isNotFound());
        mvc.perform(get(FILES + "/" + row.get("file_pk"))).andExpect(status().isNotFound());
        mvc.perform(get(FILES + "/" + fileId)).andExpect(jsonPath("$.id").value(fileId))
                .andExpect(jsonPath("$.contentUrl").value("http://localhost:7378/api/v1/files/" + fileId + "/content"));
        mvc.perform(delete(FILES + "/" + fileId)).andExpect(status().isNoContent());
        assertNull(uploads.progress(uploadId).fileId());
        assertNull(db.queryForObject("SELECT file_object_id FROM upload_session WHERE upload_id=?", Long.class, uploadId));
        postJson(UPLOADS + "/" + uploadId + "/complete", "{}", 404);
    }

    @Test
    void rangeHeadAndConditionalGet() throws Exception {
        var object = upload("abcdef");
        String path = URI.create(object.path("contentUrl").asString()).getPath();
        download(path, "bytes=1-3", 206, "bcd");
        download(path, "bytes=2-999", 206, "cdef");
        download(path, "bytes=-2", 206, "ef");
        mvc.perform(get(path).header("Range", "bytes=6-")).andExpect(status().is(416))
                .andExpect(header().string("Content-Range", "bytes */6"));
        mvc.perform(head(path)).andExpect(status().isOk()).andExpect(header().string("Content-Length", "6"))
                .andExpect(content().bytes(new byte[0]));
        mvc.perform(get(path).header("If-None-Match", "\"" + object.path("etag").asString() + "\""))
                .andExpect(status().isNotModified());
        var full = mvc.perform(get(path).header("Range", "bytes=1-2").header("If-Range", "\"old\""))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(full)).andExpect(status().isOk()).andExpect(content().string("abcdef"));
    }

    @Test
    void emptyFile() throws Exception {
        String path = URI.create(upload("").path("contentUrl").asString()).getPath();
        download(path, null, 200, "");
        mvc.perform(get(path).header("Range", "bytes=0-")).andExpect(status().is(416));
    }

    @Test
    void signedUrlAndIdempotentDeletion() throws Exception {
        var object = upload("unique payload");
        String path = FILES + "/" + object.path("id").asString();
        mvc.perform(get(path)).andExpect(status().isOk());
        var hash = DigestUtils.sha256Hex("unique payload");
        String lookup = "{\"size\":14,\"checksum\":\"" + hash + "\"}";
        assertEquals(hash, object.path("checksum").asString());
        assertTrue(postJson(FILES + "/check", lookup, 200).path("found").asBoolean());
        var link = postJson(path + "/signed-urls", "{\"expiresIn\":60}", 201);
        var url = URI.create(link.path("url").asString()).getPath();
        download(url, null, 200, "unique payload");
        mvc.perform(get(url + "x")).andExpect(status().isForbidden());
        for (int i = 0; i < 2; i++) mvc.perform(delete(path)).andExpect(status().isNoContent());
        mvc.perform(get(url)).andExpect(status().isNotFound());
        mvc.perform(get(path + "/content")).andExpect(status().isNotFound());
        assertFalse(postJson(FILES + "/check", lookup, 200).path("found").asBoolean());
    }

    @Test
    void outOfOrderRetriesAndAutomaticCompletion() throws Exception {
        String id = start();
        String path = UPLOADS + "/" + id;
        part(id, 2, "bad", 400);
        part(id, 2, "de", 200);
        part(id, 2, "de", 200);
        part(id, 2, "xy", 409);
        postJson(path + "/complete", "{}", 409);
        mvc.perform(get(path)).andExpect(jsonPath("$.uploadedParts.length()").value(1))
                .andExpect(jsonPath("$.uploadedParts[0]").value(2)).andExpect(jsonPath("$.uploadedBytes").value(2));
        part(id, 1, "abc", 200);
        part(id, 1, "abc", 200);
        part(id, 1, "xyz", 409);
        String fileId = awaitStatus(id, UploadStatus.COMPLETED).fileId();
        assertNotNull(fileId);
        var metadata = postJson(path + "/complete", "{}", 200);
        assertEquals(fileId, metadata.path("id").asString());
        assertEquals(DigestUtils.sha256Hex("abcde"), metadata.path("checksum").asString());
        download(FILES + "/" + fileId + "/content", null, 200, "abcde");
        mvc.perform(delete(path)).andExpect(status().isConflict());
    }

    @Test
    void validationAndUnknownIds() throws Exception {
        postJson(UPLOADS, "{}", 400);
        postJson(UPLOADS, "{\"filename\":\"x\",\"totalSize\":10001,\"partSize\":1}", 413);
        mvc.perform(get(UPLOADS + "/missing")).andExpect(status().isNotFound());
        mvc.perform(get(FILES + "/missing")).andExpect(status().isNotFound());
    }

    private Path staging(String id) {
        return db.queryForObject("select bucket_name, object_key from upload_session where upload_id=?",
                (rs, row) -> {
                    String key = rs.getString("object_key");
                    return Path.of("target/test-objects", rs.getString("bucket_name"), "app-legacy",
                            key.substring(0, 2), key.substring(2, 4), key + ".parts");
                }, id);
    }

    @Test
    void cancelIsIdempotent() throws Exception {
        String id = start();
        Path dir = staging(id);
        part(id, 1, "abc", 200);
        assertTrue(Files.exists(dir));
        for (int i = 0; i < 2; i++) mvc.perform(delete(UPLOADS + "/" + id)).andExpect(status().isNoContent());
        assertFalse(Files.exists(dir));
        assertEquals(UploadStatus.ABORTED, uploads.progress(id).status());
        part(id, 2, "de", 409);
    }

    @Test
    void expiryCleansPartialBytesAndTerminalRetention() throws Exception {
        String id = start();
        part(id, 1, "abc", 200);
        Path dir = staging(id);
        db.update("update upload_session set expires_at='2000-01-01' where upload_id=?", id);
        cleanup.run();
        assertEquals(UploadStatus.EXPIRED, uploads.progress(id).status());
        assertFalse(Files.exists(dir));
        db.update("update upload_session set updated_at='2000-01-01' where upload_id=?", id);
        retention.run();
        mvc.perform(get(UPLOADS + "/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void recoverPublishedObjectAfterRegistrationFailure(@Autowired io.restfs.file.ChecksumWorker worker) throws Exception {
        String id = start();
        part(id, 1, "abc", 200);
        db.execute("ALTER TABLE file_object ADD CONSTRAINT simulate_failure CHECK (file_size <> 5 OR original_name <> 'rollback.txt')");
        try {
            db.update("update upload_session set original_name='rollback.txt' where upload_id=?", id);
            part(id, 2, "de", 200);
            awaitStatus(id, UploadStatus.RECOVERING);
        } finally {
            db.execute("ALTER TABLE file_object DROP CONSTRAINT simulate_failure");
        }
        recovery.run();
        var progress = awaitStatus(id, UploadStatus.COMPLETED);
        assertEquals(UploadStatus.COMPLETED, progress.status());
        download(FILES + "/" + progress.fileId() + "/content", null, 200, "abcde");
        worker.run();
        assertEquals(DigestUtils.sha256Hex("abcde"), uploads.complete(id).getChecksum());
    }

    @Test
    void concurrentSamePartCannotOverwrite() throws Exception {
        String id = start();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(2);
            var results = java.util.stream.Stream.of("abc", "xyz").map(data -> executor.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                try {
                    uploads.write(id, 1, new MockMultipartFile("file", data.getBytes()));
                    return data;
                } catch (ApiException ex) {
                    assertEquals(ErrorCode.CONFLICT, ex.getCode());
                    return "";
                }
            })).toList();
            var winner = results.getFirst().get(10, TimeUnit.SECONDS) + results.getLast().get(10, TimeUnit.SECONDS);
            assertEquals(3, winner.length());
            part(id, 2, "de", 200);
            download(FILES + "/" + awaitStatus(id, UploadStatus.COMPLETED).fileId() + "/content", null, 200, winner + "de");
        }
    }

    @Test
    void actualHttpMultipartPutAndDownload() throws Exception {
        String id = start();
        String base = "http://127.0.0.1:" + port;
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            for (int i = 1; i <= 2; i++) {
                String data = i == 1 ? "abc" : "de";
                String body = "--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"part\"\r\n"
                        + "Content-Type: application/octet-stream\r\n\r\n" + data + "\r\n--test--\r\n";
                var request = java.net.http.HttpRequest.newBuilder(URI.create(base + UPLOADS + "/" + id + "/parts/" + i)).header("Authorization", TestApps.bearer("legacy"))
                        .header("Content-Type", "multipart/form-data; boundary=test")
                        .PUT(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
                var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
            }
            String url = base + FILES + "/" + awaitStatus(id, UploadStatus.COMPLETED).fileId() + "/content";
            var get = java.net.http.HttpRequest.newBuilder(URI.create(url)).header("Authorization", TestApps.bearer("legacy")).header("Range", "bytes=1-3").build();
            var result = client.send(get, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(206, result.statusCode());
            assertEquals("bcd", result.body());
        }
    }

    @Test
    void maintenanceCompletesTaskAfterLastPartCommit() throws Exception {
        String id = start();
        part(id, 1, "abc", 200);
        Files.writeString(staging(id).resolve("2"), "de");
        db.update("""
                insert into upload_part(task_id,part_number,part_size,checksum,etag,status,created_at,updated_at)
                values((select id from upload_session where upload_id=?),2,2,?,'2',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, DigestUtils.sha256Hex("de"), PartStatus.READY.name());
        db.update("update upload_session set uploaded_parts=2, uploaded_bytes=5, updated_at='2000-01-01' where upload_id=?", id);
        db.update("update upload_session set expires_at='2000-01-01' where upload_id=?", id);
        cleanup.run();
        assertEquals(UploadStatus.UPLOADING, uploads.progress(id).status());
        recovery.run();
        download(FILES + "/" + awaitStatus(id, UploadStatus.COMPLETED).fileId() + "/content", null, 200, "abcde");
    }

    private String leasedUpload() throws Exception {
        String id = start();
        db.update("""
                insert into upload_part(task_id,part_number,part_size,checksum,status,lease_until,created_at,updated_at)
                values((select id from upload_session where upload_id=?),1,3,?,?,'2099-01-01',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, id, DigestUtils.sha256Hex("abc"), PartStatus.WRITING.name());
        part(id, 1, "abc", 409);
        return id;
    }

    private void expirePartLease(String id) {
        db.update("update upload_part set lease_until='2000-01-01' where task_id=(select id from upload_session where upload_id=?)", id);
    }

    @Test
    void cancellationFencesWritersUntilCleanup() throws Exception {
        String id = leasedUpload();
        mvc.perform(delete(UPLOADS + "/" + id)).andExpect(status().isNoContent());
        assertEquals(UploadStatus.ABORTING, uploads.progress(id).status());
        expirePartLease(id);
        part(id, 1, "abc", 409);
        uploads.cancel(id);
        assertEquals(UploadStatus.ABORTED, uploads.progress(id).status());
    }

    @Test
    void recoveryOfStaleWriteLease() throws Exception {
        String id = leasedUpload();
        expirePartLease(id);
        part(id, 1, "abc", 200);
        assertEquals(3, uploads.progress(id).uploadedBytes());
        uploads.cancel(id);
    }

    @Test
    void multipartOverRealHttpHasExactFramingAndLength() throws Exception {
        var file = upload("abcdefghij");
        var uri = URI.create("http://127.0.0.1:" + port + FILES + "/" + file.path("id").asString() + "/content");
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var req = java.net.http.HttpRequest.newBuilder(uri).header("Authorization", TestApps.bearer("legacy"))
                    .header("Range", "bytes=-2, 20-30, 0-1, 4-5")
                    .header("If-Range", "\"" + file.path("etag").asString() + "\"").build();
            var response = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Range").isEmpty());
            assertEquals(response.body().length, response.headers().firstValueAsLong("Content-Length").orElseThrow());
            var type = MediaType.parseMediaType(response.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("multipart", type.getType());
            assertEquals("byteranges", type.getSubtype());
            String boundary = type.getParameter("boundary");
            assertNotNull(boundary);
            String prefix = "--" + boundary + "\r\nContent-Type: text/plain\r\nContent-Range: bytes ";
            String expected = prefix + "8-9/10\r\n\r\nij\r\n"
                    + prefix + "0-1/10\r\n\r\nab\r\n"
                    + prefix + "4-5/10\r\n\r\nef\r\n--" + boundary + "--\r\n";
            assertArrayEquals(expected.getBytes(java.nio.charset.StandardCharsets.US_ASCII), response.body());
        }
    }

    @Test
    void rangeSetNormalizationAndRejection() throws Exception {
        String path = URI.create(upload("abcdef").path("contentUrl").asString()).getPath();
        download(path, "BYTES=99-, 1-2, -0", 206, "bc");
        download(path, "bytes=4-5,0-1,1-4,0-1", 206, "abcdef");
        download(path, "bytes=3-999999999999999999999999", 206, "def");
        download(path, "bytes=-999999999999999999999999", 206, "abcdef");
        download(path, "bytes=999999999999999999999999-,2-", 206, "cdef");
        download(path, "items=1-2,4-5", 200, "abcdef");
        for (String spec : new String[]{"6-8,99-,-0", "0-1,4-2", "xx-1", "0-1,".repeat(101)}) {
            mvc.perform(get(path).header("Range", "bytes=" + spec))
                    .andExpect(status().is(416)).andExpect(header().string("Content-Range", "bytes */6"));
        }
    }

    @Test
    void conditionalRequestsPrecedeMultipleRanges() throws Exception {
        String path = URI.create(upload("abcdef").path("contentUrl").asString()).getPath();
        String ranges = "bytes=0-1,4-5";
        var headers = mvc.perform(head(path).header("Range", ranges)).andExpect(status().isOk())
                .andExpect(header().string("Content-Length", "6")).andExpect(header().doesNotExist("Content-Range"))
                .andReturn().getResponse();
        String etag = headers.getHeader("ETag");
        mvc.perform(get(path).header("Range", ranges).header("If-Match", "W/" + etag))
                .andExpect(status().isPreconditionFailed());
        mvc.perform(get(path).header("Range", ranges).header("If-Unmodified-Since", "Thu, 01 Jan 1970 00:00:00 GMT"))
                .andExpect(status().isPreconditionFailed());
        mvc.perform(get(path).header("Range", ranges).header("If-None-Match", "W/" + etag))
                .andExpect(status().isNotModified());
        for (String validator : new String[]{"W/" + etag, "\"other\"", "Thu, 01 Jan 2099 00:00:00 GMT"}) {
            var result = mvc.perform(get(path).header("Range", ranges).header("If-Range", validator))
                    .andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andExpect(content().string("abcdef"));
        }
        var result = mvc.perform(get(path).header("Range", ranges)
                .header("If-Range", headers.getHeader("Last-Modified"))).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isPartialContent())
                .andExpect(content().contentTypeCompatibleWith("multipart/byteranges"));
    }

    @Test
    void signedMultipartDownloadKeepsCacheAndAttachmentPolicy() throws Exception {
        String id = upload("abcdef").path("id").asString();
        var link = postJson(FILES + "/" + id + "/signed-urls", "{\"expiresIn\":60}", 201);
        var result = mvc.perform(get(URI.create(link.path("url").asString()).getPath())
                .param("download", "true").header("Range", "bytes=0-0,5-"))
                .andExpect(request().asyncStarted()).andReturn();
        var response = mvc.perform(asyncDispatch(result)).andExpect(status().isPartialContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("Content-Disposition")).andReturn().getResponse();
        String body = response.getContentAsString();
        assertTrue(body.contains("Content-Type: application/octet-stream\r\nContent-Range: bytes 0-0/6\r\n\r\na\r\n"));
        assertTrue(body.contains("Content-Range: bytes 5-5/6\r\n\r\nf\r\n"));
    }

    @Test
    void bucketScopedDeduplicationDownloadAndDelete() throws Exception {
        String data = "same bytes";
        String hash = DigestUtils.sha256Hex(data);
        String query = "{\"size\":10,\"checksum\":\"" + hash + "\"";
        for (String bucket : java.util.List.of("atlas", "imtp")) {
            String check = query + ",\"space\":\"local-" + bucket + "\"}";
            assertFalse(postJson(FILES + "/check", check, 200).path("found").asBoolean());
            var response = mvc.perform(multipart(FILES).file(
                        new MockMultipartFile("file", "a.txt", "text/plain", data.getBytes())).param("space", "local-" + bucket))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.space").value("local-" + bucket))
                    .andReturn().getResponse();
            String id = json.readTree(response.getContentAsByteArray()).path("id").asString();
            assertEquals(id, postJson(FILES + "/check", check, 200).path("fileId").asString());
            String key = db.queryForObject("select object_key from file_object where file_id=?", String.class, id);
            assertTrue(Files.exists(Path.of("target/test-objects", bucket, "app-legacy", key.substring(0, 2), key.substring(2, 4), key)));
        }
        assertFalse(postJson(FILES + "/check", query + "}", 200).path("found").asBoolean());
        String atlas = postJson(FILES + "/check", query + ",\"space\":\"local-atlas\"}", 200).path("fileId").asString();
        String imtp = postJson(FILES + "/check", query + ",\"space\":\"local-imtp\"}", 200).path("fileId").asString();
        assertNotEquals(atlas, imtp);
        mvc.perform(delete(FILES + "/" + atlas)).andExpect(status().isNoContent());
        download(FILES + "/" + imtp + "/content", null, 200, data);
        mvc.perform(delete(FILES + "/" + imtp)).andExpect(status().isNoContent());
    }

    @Test
    void uploadAndExpiryUsePersistedBucket() throws Exception {
        String request = """
                {"filename":"test.txt","totalSize":5,"partSize":3,"space":"local-atlas"}
                """;
        var session = postJson(UPLOADS, request, 201);
        assertEquals("local-atlas", session.path("space").asString());
        String id = session.path("uploadId").asString();
        part(id, 2, "de", 200);
        var dir = staging(id);
        assertTrue(Files.exists(dir.resolve("2")));
        part(id, 1, "abc", 200);
        String fileId = awaitStatus(id, UploadStatus.COMPLETED).fileId();
        assertFalse(Files.exists(dir));
        mvc.perform(get(FILES + "/" + fileId)).andExpect(jsonPath("$.space").value("local-atlas"));
        download(FILES + "/" + fileId + "/content", "bytes=1-2", 206, "bc");
        String other = postJson(UPLOADS, request, 201).path("uploadId").asString();
        part(other, 1, "abc", 200);
        db.update("update upload_session set expires_at='2000-01-01' where upload_id=?", other);
        db.update("update file_object set status='DELETING' where file_id=?", fileId);
        cleanup.run();
        assertFalse(Files.exists(staging(other)));
        assertEquals(UploadStatus.EXPIRED, uploads.progress(other).status());
        assertEquals(0, db.queryForObject("select count(*) from file_object where file_id=?", Integer.class, fileId));
    }

    @Test
    void unknownOrUnsafeBucketsAreRejected() throws Exception {
        for (String bucket : java.util.List.of("unknown", "../atlas", "ATLAS", "atlas/other", "")) {
            mvc.perform(multipart(FILES).file(new MockMultipartFile("file", "x", "text/plain", new byte[]{1}))
                    .param("bucket", bucket)).andExpect(status().isBadRequest());
        }
        postJson(UPLOADS, """
                {"bucket":"unknown","filename":"test.txt","totalSize":5,"partSize":3}
                """, 400);
        assertEquals("default", upload("default").path("space").asString());
    }

    @TestConfiguration
    static class Counters {
        @Bean
        SqlCounter sqlCounter() { return new SqlCounter(); }
    }

    @Intercepts(@Signature(type = StatementHandler.class, method = "prepare",
            args = {java.sql.Connection.class, Integer.class}))
    static class SqlCounter implements Interceptor {
        final ThreadLocal<java.util.List<String>> statements = new ThreadLocal<>();

        final ThreadLocal<java.util.List<String>> plans = new ThreadLocal<>();

        @Override public Object intercept(Invocation call) throws Throwable {
            if (plans.get() != null) {
                var handler = (StatementHandler) call.getTarget();
                var query = handler.getBoundSql().getSql().strip();
                if (query.startsWith("SELECT") && query.contains("ORDER BY") && query.contains("LIMIT")) {
                    var conn = (java.sql.Connection) call.getArgs()[0];
                    try (var stmt = conn.prepareStatement("EXPLAIN " + query)) {
                        handler.getParameterHandler().setParameters(stmt);
                        try (var rows = stmt.executeQuery()) {
                            rows.next();
                            plans.get().add(rows.getString(1));
                        }
                    }
                }
            }
            var sql = statements.get();
            if (sql != null) sql.add(((StatementHandler) call.getTarget()).getBoundSql().getSql().strip());
            return call.proceed();
        }
    }

    @Test
    void newPartHasThreeStatementsAndOneStreamWithDigest(@Autowired SqlCounter counter) throws Exception {
        String id = start();
        var data = new MockMultipartFile("file", "abc".getBytes()) {
            int opens;
            public java.io.InputStream getInputStream() throws java.io.IOException {
                assertEquals(1, ++opens);
                return super.getInputStream();
            }
        };
        var sql = new java.util.ArrayList<String>();
        counter.statements.set(sql);
        try {
            uploads.writeAsync(id, 1, data, DigestUtils.sha256Hex("abc"));
            assertEquals(3, sql.size(), sql.toString());
            assertTrue(sql.get(0).startsWith("INSERT INTO upload_part"));
            assertTrue(sql.get(1).startsWith("UPDATE upload_session"));
            assertTrue(sql.get(2).startsWith("UPDATE upload_part"));
            sql.clear();
            uploads.progress(id);
            assertEquals(2, sql.size());
            assertTrue(sql.get(1).startsWith("SELECT part_number FROM"));
        } finally {
            counter.statements.remove();
            uploads.cancel(id);
        }
    }

    @Test
    void commitFailureRollsBackCountersAndImmediatelyReleasesLease() throws Exception {
        String id = start();
        Long task = db.queryForObject("select id from upload_session where upload_id=?", Long.class, id);
        db.execute("alter table upload_part add constraint fail_ready check (task_id <> " + task + " or status <> 'READY')");
        try {
            part(id, 1, "abc", 503);
            assertEquals(0, uploads.progress(id).uploadedBytes());
        } finally {
            db.execute("alter table upload_part drop constraint fail_ready");
        }
        part(id, 1, "abc", 200);
        assertEquals(3, uploads.progress(id).uploadedBytes());
        uploads.cancel(id);
    }

    @Test
    void keyedFileReplayChecksBytesAndDoesNotCreateSecondObject() throws Exception {
        String hash = DigestUtils.sha256Hex("abc");
        String first = null;
        for (String body : java.util.List.of("abc", "abc", "xyz")) {
            var response = mvc.perform(multipart(FILES).file(new MockMultipartFile("file","a","text/plain",body.getBytes()))
                    .header("Idempotency-Key", "file-test").header("X-Checksum-SHA256", hash)).andReturn().getResponse();
            if (body.equals("xyz")) {
                assertEquals(409, response.getStatus());
                continue;
            }
            assertEquals(201, response.getStatus(), response.getContentAsString());
            String id = json.readTree(response.getContentAsByteArray()).path("id").asString();
            if (first == null) first = id;
            else assertEquals(first, id);
        }
        mvc.perform(multipart(FILES).file(new MockMultipartFile("file","a","text/plain","xyz".getBytes()))
                .header("X-Checksum-SHA256", hash)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECKSUM_MISMATCH"));
    }

    @Test
    void keyedStartResumeAndStrictChecksum() throws Exception {
        mvc.perform(get("/api/v1/upload-capabilities")).andExpect(status().isOk())
                .andExpect(jsonPath("$.maxParts").value(10000)).andExpect(jsonPath("$.maxPartSize").value(20971520))
                .andExpect(jsonPath("$.spaces[0].minPartSize").value(1));
        String body = """
                {"filename":"resume.bin","totalSize":5,"partSize":3,"checksum":"%s"}
                """.formatted(DigestUtils.sha256Hex("abcde"));
        var create = post(UPLOADS).header("Idempotency-Key", "resume-key")
                .contentType(MediaType.APPLICATION_JSON).content(body);
        var result = mvc.perform(create).andExpect(status().isCreated()).andExpect(jsonPath("$.partSize").value(3))
                .andReturn().getResponse();
        String id = json.readTree(result.getContentAsByteArray()).path("uploadId").asString();
        part(id, 1, "abc", 200);
        mvc.perform(create).andExpect(status().isCreated()).andExpect(jsonPath("$.uploadId").value(id))
                .andExpect(jsonPath("$.uploadedParts[0]").value(1));
        mvc.perform(post(UPLOADS).header("Idempotency-Key", "resume-key")
                .contentType(MediaType.APPLICATION_JSON).content(body.replace("resume.bin","other.bin")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        part(id, 2, "XY", 200);
        var failed = awaitStatus(id, UploadStatus.FAILED);
        assertEquals(ErrorCode.CHECKSUM_MISMATCH, failed.errorCode());
        assertNull(failed.fileId());
        uploads.cancel(id);
    }

    @Test
    void coldPlanReloadsAndCachedPlanCannotBypassExpiry() throws Exception {
        var task = uploads.start(new UploadRequest("cold", null, 5L, 3, null, null));
        String id = task.getUploadId();
        var cache = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(uploads, "plans");
        assertNotNull(cache);
        cache.clear();
        part(id, 1, "abc", 200);
        db.update("update upload_session set expires_at='2000-01-01' where upload_id=?", id);
        part(id, 2, "de", 409);
        assertEquals(java.util.List.of(1), uploads.progress(id).uploadedParts());
        uploads.cancel(id);
    }

    @Test
    void invalidPartDigestNeverAdvancesProgress() throws Exception {
        String id = start();
        for (String data : java.util.List.of("xyz","abc","xyz")) {
            mvc.perform(multipart(HttpMethod.PUT, UPLOADS + "/" + id + "/parts/1")
                    .file("file", data.getBytes()).header("X-Part-SHA256", DigestUtils.sha256Hex("abc")))
                    .andExpect(status().is(data.equals("abc") ? 200 : 409));
        }
        assertEquals(3, uploads.progress(id).uploadedBytes());
        part(id, 2, "de", 200);
        download(FILES + "/" + awaitStatus(id, UploadStatus.COMPLETED).fileId() + "/content", null, 200, "abcde");
    }

    @Test
    void concurrentDifferentPartsCompleteOnce() throws Exception {
        var task = uploads.start(new UploadRequest("parallel", null, 32L, 1, null, null,
                DigestUtils.sha256Hex("x".repeat(32))));
        String id = task.getUploadId();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var requests = java.util.stream.IntStream.rangeClosed(1, 32)
                    .mapToObj(i -> pool.submit(() -> uploads.writeAsync(id, i,
                            new MockMultipartFile("file", new byte[]{120}), null))).toList();
            for (var result : requests) result.get(20, TimeUnit.SECONDS);
        }
        var progress = awaitStatus(id, UploadStatus.COMPLETED);
        assertEquals(32, progress.uploadedParts().size());
        assertEquals(32, progress.uploadedBytes());
        assertEquals(progress.fileId(), uploads.complete(id).getFileId());
    }

    @Test
    void retentionDeletesPartsAndOldTerminalSessionsInBatches(@Autowired SqlCounter counter) throws Exception {
        String active = start();
        String recent = start();
        String first = start();
        String second = start();
        uploads.cancel(recent);
        for (String id : java.util.List.of(first, second)) {
            part(id, 1, "abc", 200);
            part(id, 2, "de", 200);
            awaitStatus(id, UploadStatus.COMPLETED);
        }
        var keys = db.queryForList("select id from upload_session where upload_id in (?,?)", Long.class, first, second);
        db.update("update upload_session set updated_at='2000-01-01' where upload_id in (?,?,?)", first, second, active);
        var sql = new java.util.ArrayList<String>();
        counter.statements.set(sql);
        try {
            retention.run();
        } finally {
            counter.statements.remove();
        }
        assertTrue(sql.stream().anyMatch(q -> q.startsWith("DELETE FROM upload_part") && q.contains("task_id IN")));
        assertTrue(sql.stream().anyMatch(q -> q.startsWith("DELETE FROM upload_session") && q.contains("id IN")));
        assertEquals(0, db.queryForObject("select count(*) from upload_part where task_id in (?,?)",
                Integer.class, keys.getFirst(), keys.getLast()));
        assertEquals(UploadStatus.PENDING, uploads.progress(active).status());
        assertEquals(UploadStatus.ABORTED, uploads.progress(recent).status());
        uploads.cancel(active);
    }

    @Test
    void maintenanceScansUseStatusIndexes(@Autowired SqlCounter counter) {
        var plans = new java.util.ArrayList<String>();
        counter.plans.set(plans);
        try {
            recovery.run();
            cleanup.run();
            retention.run();
        } finally {
            counter.plans.remove();
        }
        assertTrue(plans.size() >= 14, plans.toString());
        for (var index : java.util.List.of("idx_expiry", "idx_recovery", "idx_retention", "idx_delete")) {
            assertTrue(plans.stream().anyMatch(plan -> plan.contains(index)), plans.toString());
        }
        for (String plan : plans) {
            assertTrue(plan.contains("idx_"), plan);
        }
    }

    @Test
    void progressIncludesFileMetadataWithoutAnotherQuery(@Autowired SqlCounter counter) throws Exception {
        String id = start();
        String path = UPLOADS + "/" + id;
        part(id, 1, "abc", 200);
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.file").doesNotExist());
        part(id, 2, "de", 200);
        String fileId = awaitStatus(id, UploadStatus.COMPLETED).fileId();
        var sql = new java.util.ArrayList<String>();
        counter.statements.set(sql);
        JsonNode result;
        try {
            var response = mvc.perform(get(path)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.fileId").value(fileId))
                    .andExpect(jsonPath("$.file.id").value(fileId))
                    .andExpect(jsonPath("$.file.contentUrl").value("http://localhost:7378/api/v1/files/" + fileId + "/content"))
                    .andReturn().getResponse();
            result = json.readTree(response.getContentAsByteArray());
            assertEquals(3, sql.size(), sql.toString());
        } finally {
            counter.statements.remove();
        }
        var detail = mvc.perform(get(FILES + "/" + fileId)).andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(json.readTree(detail.getContentAsByteArray()), result.path("file"));
        mvc.perform(delete(FILES + "/" + fileId)).andExpect(status().isNoContent());
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.file").doesNotExist())
                .andExpect(jsonPath("$.fileId").doesNotExist());
    }

    private long operations(String metric) {
        return meters.find(metric).tag("storage", "LOCAL").timers().stream()
                .mapToLong(io.micrometer.core.instrument.Timer::count).sum();
    }

    @Test
    void metricsExcludeReplaysAndCountAsyncMergeAndDownload() throws Exception {
        String id = start();
        double before = meters.counter("restfs.upload.bytes", "storage", "LOCAL").count();
        long parts = operations("restfs.upload.part");
        long merges = operations("restfs.upload.merge");
        long downloads = operations("restfs.storage.download");
        part(id, 1, "abc", 200);
        part(id, 1, "abc", 200);
        part(id, 2, "de", 200);
        var file = awaitStatus(id, UploadStatus.COMPLETED);
        uploads.complete(id);
        download(FILES + "/" + file.fileId() + "/content", null, 200, "abcde");
        assertEquals(before + 5, meters.get("restfs.upload.bytes").tag("storage", "LOCAL").counter().count());
        assertEquals(parts + 2, operations("restfs.upload.part"));
        assertEquals(merges + 1, operations("restfs.upload.merge"));
        assertEquals(downloads + 1, operations("restfs.storage.download"));
    }

    @Test
    void thumbnailHitsDoNotCountAsGenerations() throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(150, 100, BufferedImage.TYPE_INT_RGB), "png", out);
        String path = uploadImage(out.toByteArray(), "image/png") + "/content?thumbnail=small";
        long before = operations("restfs.thumbnail.generate");
        fetch(path);
        fetch(path);
        assertEquals(before + 1, operations("restfs.thumbnail.generate"));
    }
}
