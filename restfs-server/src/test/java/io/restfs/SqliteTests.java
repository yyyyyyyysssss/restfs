package io.restfs;

import io.restfs.auth.ConsoleMapper;
import io.restfs.file.ChecksumWorker;
import io.restfs.file.FileObjectMapper;
import io.restfs.file.FileService;
import io.restfs.storage.*;
import io.restfs.support.Maintenance;
import io.restfs.upload.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {"restfs.db.type=sqlite", "restfs.auth.master-key=" + TestApps.MASTER,
        "restfs.cleanup.enabled=false", "restfs.retention.enabled=true", "restfs.checksum.interval=1h"})
@org.springframework.test.annotation.DirtiesContext
class SqliteTests {
    @TempDir static Path root;

    @Test void storagePollingIsOffByDefault(@Autowired org.springframework.context.ApplicationContext context) {
        assertFalse(context.containsBean("storageRefreshJob"));
    }

    @DynamicPropertySource
    static void paths(DynamicPropertyRegistry props) {
        props.add("RESTFS_SQLITE_PATH", () -> root.resolve("test.db").toString());
        props.add("file.root", () -> root.resolve("objects").toString());
    }

    @Autowired JdbcTemplate db;
    @Autowired UploadService uploads;
    @Autowired FileService files;
    @Autowired UploadGrantMapper grants;
    @Autowired UploadRetentionJob retention;
    @Autowired ConsoleMapper console;
    @Autowired FileObjectMapper objects;
    @Autowired UploadSessionMapper sessions;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired Maintenance maintenance;

    @Test void bootstrapAndConcurrentParts() {
        assertEquals("wal", db.queryForObject("PRAGMA journal_mode", String.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM storage_instance", Integer.class));
        var file = uploads.simple(part(1), null, null, "simple", null);
        assertNotNull(file.getId());
        new ResourceDatabasePopulator(new ClassPathResource("sql/sqlite.sql")).execute(db.getDataSource());
        assertEquals(file.getFileId(), uploads.simple(part(1), null, null, "simple", null).getFileId());
        var request = new UploadRequest("parts.bin", "application/octet-stream", 8L, 1, null, null);
        var id = uploads.start(request, "multipart").getUploadId();
        uploads.write(id, 1, part(1));
        uploads.write(id, 1, part(1));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var writes = IntStream.rangeClosed(2, 8).mapToObj(n ->
                    CompletableFuture.runAsync(() -> uploads.write(id, n, part(n)), pool)).toList();
            writes.forEach(CompletableFuture::join);
        }
        assertEquals(UploadStatus.COMPLETED, uploads.progress(id).status());
        assertEquals(8, uploads.progress(id).file().size());
        assertEquals(2, db.queryForObject("SELECT count(*) FROM file_object", Integer.class));
        var daily = console.daily(LocalDateTime.now(ZoneOffset.UTC).minusDays(1));
        assertEquals(2L, daily.stream().mapToLong(day -> ((Number) day.get("files")).longValue()).sum());
        daily.forEach(day -> LocalDate.parse(day.get("dt").toString()));
        grants.insert(new UploadGrant("expired", LocalDateTime.now(ZoneOffset.UTC).minusHours(1)));
        db.update("UPDATE upload_session SET updated_at='2000-01-01T00:00:00.000'");
        retention.run();
        assertEquals(0, db.queryForObject("SELECT count(*) FROM upload_grant", Integer.class));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM upload_part", Integer.class));
    }

    @Test void deleteInterruptsBackgroundChecksum() throws Exception {
        var request = new UploadRequest("clip.mp4", "video/mp4", 2L, 1, null, null);
        var id = uploads.start(request, "cancel-checksum").getUploadId();
        uploads.write(id, 1, part(1));
        uploads.write(id, 2, part(2));
        var file = uploads.complete(id);
        db.update("UPDATE file_object SET checksum=NULL, checksum_due_at='2000-01-01T00:00:00.000' WHERE id=?", file.getId());
        var registry = mock(StorageRegistry.class);
        var storage = mock(StorageProvider.class);
        var buckets = mock(Buckets.class);
        when(registry.bucketMap()).thenReturn(java.util.Map.of(file.getStorageId(), java.util.List.of(file.getBucketName())));
        when(registry.ids()).thenReturn(java.util.Set.of(file.getStorageId()));
        when(registry.require(file.getStorageId())).thenReturn(storage);
        when(buckets.names()).thenReturn(java.util.Set.of(file.getBucketName()));
        var worker = new ChecksumWorker(maintenance, objects, registry, buckets);
        org.springframework.test.util.ReflectionTestUtils.setField(worker, "lease", Duration.ofMinutes(15));
        org.springframework.test.util.ReflectionTestUtils.setField(worker, "batch", 10);
        var service = new FileService(objects, sessions, tx, registry, buckets, worker);
        var reading = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        when(storage.openSequential(file.location(), 2L)).thenReturn(new java.io.InputStream() {
            @Override public int read() throws java.io.IOException {
                reading.countDown();
                try {
                    if (!closed.await(5, TimeUnit.SECONDS)) throw new AssertionError("Read was not cancelled");
                } catch (InterruptedException ex) { throw new java.io.IOException(ex); }
                throw new java.io.IOException("Read aborted");
            }
            @Override public void close() { closed.countDown(); }
        });
        doAnswer(invocation -> {
            assertEquals(0, closed.getCount(), "Checksum stream still open during delete");
            return null;
        }).when(storage).delete(file.location());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var task = executor.submit(worker::run);
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            service.delete(file.getFileId());
            task.get(5, TimeUnit.SECONDS);
        }
        verify(storage).delete(file.location());
        assertNull(objects.selectById(file.getId()));
        assertNull(uploads.progress(id).file());
    }

    @Test void historySurvivesPendingAndCompletedDelete() {
        var request = new UploadRequest("history.bin", "application/octet-stream", 2L, 1, null, null);
        var id = uploads.start(request, "history-delete").getUploadId();
        uploads.write(id, 1, part(1));
        uploads.write(id, 2, part(2));
        var fileId = uploads.progress(id).fileId();
        assertNotNull(fileId);
        db.update("UPDATE file_object SET status='DELETING' WHERE file_id=?", fileId);
        assertNull(uploads.progress(id).file());
        files.delete(fileId);
        var history = uploads.progress(id);
        assertNull(history.file());
        assertEquals(UploadStatus.COMPLETED, history.status());
        assertEquals(2, history.uploadedParts().size());
    }

    @Test void onlyAnIdenticalInFlightPartIsRetryable() {
        var request = new UploadRequest("busy.bin", "application/octet-stream", 2L, 1, null, null);
        var id = uploads.start(request, "busy-part").getUploadId();
        byte[] bytes = {1};
        var first = new MockMultipartFile("file", bytes) {
            @Override public java.io.InputStream getInputStream() throws java.io.IOException {
                var busy = assertThrows(io.restfs.api.ApiException.class, () -> uploads.write(id, 1, part(1)));
                assertEquals(io.restfs.api.ErrorCode.PART_WRITE_IN_PROGRESS, busy.getCode());
                var mismatch = assertThrows(io.restfs.api.ApiException.class, () -> uploads.write(id, 1, part(2)));
                assertEquals(io.restfs.api.ErrorCode.CONFLICT, mismatch.getCode());
                return super.getInputStream();
            }
        };
        uploads.writeAsync(id, 1, first, org.apache.commons.codec.digest.DigestUtils.sha256Hex(bytes));
        uploads.write(id, 1, part(1));
        assertEquals(1, uploads.progress(id).uploadedBytes());
        uploads.cancel(id);
    }

    @Test void cancelDuringLastWritePreventsMerge() {
        var request = new UploadRequest("cancel.bin", "application/octet-stream", 2L, 1, null, null);
        var id = uploads.start(request, "cancel-during-write").getUploadId();
        uploads.write(id, 1, part(1));
        byte[] bytes = {2};
        var last = new MockMultipartFile("file", bytes) {
            @Override public java.io.InputStream getInputStream() throws java.io.IOException {
                uploads.cancel(id);
                assertEquals(UploadStatus.ABORTING, uploads.progress(id).status());
                return super.getInputStream();
            }
        };
        assertThrows(io.restfs.api.ApiException.class, () -> uploads.writeAsync(id, 2, last,
                org.apache.commons.codec.digest.DigestUtils.sha256Hex(bytes)));
        var progress = uploads.progress(id);
        assertEquals(UploadStatus.ABORTING, progress.status());
        assertEquals(1, progress.uploadedBytes());
        assertNull(progress.file());
        uploads.cancel(id);
        assertEquals(UploadStatus.ABORTED, uploads.progress(id).status());
    }

    private MockMultipartFile part(int n) {
        return new MockMultipartFile("file", "part.bin", "application/octet-stream", new byte[]{(byte)n});
    }
}
