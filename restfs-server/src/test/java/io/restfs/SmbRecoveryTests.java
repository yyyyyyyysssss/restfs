package io.restfs;

import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import io.restfs.storage.*;
import io.restfs.upload.*;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "restfs.auth.master-key=" + TestApps.MASTER, "file.root=target/smb-recovery",
        "spring.datasource.url=jdbc:h2:mem:smbRecovery;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "file.bucket=restfs", "restfs.checksum.interval=1h"
})
class SmbRecoveryTests {
    @Autowired UploadService uploads;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean StorageRegistry registry;

    private final StorageProvider storage = mock(StorageProvider.class);
    private byte[] remote;
    private volatile boolean renamed;

    @BeforeEach void setup() throws Exception {
        TestApps.seed(db, "legacy");
        doReturn(storage).when(registry).require("LOCAL");
        when(storage.type()).thenReturn(StorageType.SMB);
        when(storage.initiate(any(), any())).thenAnswer(call -> {
            var key = call.<ObjectKey>getArgument(0);
            assertEquals(1, db.queryForObject("select count(*) from upload_session where object_key=?",
                    Integer.class, key.key()));
            return key.key();
        });
        when(storage.writePart(any(), any(), anyInt(), anyLong(), any(), anyLong())).thenAnswer(call -> {
            try (var input = call.<Supplier<InputStream>>getArgument(4).get()) {
                byte[] part = input.readAllBytes();
                System.arraycopy(part, 0, remote, Math.toIntExact(call.<Long>getArgument(3)), part.length);
                return DigestUtils.sha256Hex(part);
            }
        });
        when(storage.complete(any(), any(), anyList(), anyString())).thenAnswer(call -> {
            assertFalse(renamed, "second rename after a successful publication");
            renamed = true;
            return Optional.empty();
        });
        when(storage.stat(any())).thenAnswer(call -> renamed
                ? Optional.of(new StorageProvider.Metadata("published", remote.length)) : Optional.empty());
        when(storage.openSequential(any(), anyLong())).thenAnswer(call -> new ByteArrayInputStream(remote));
    }

    private String start(int size, int partSize) {
        remote = new byte[size];
        return uploads.start(new UploadRequest("sample.bin", "application/octet-stream",
                (long) size, partSize, "restfs", "LOCAL")).getUploadId();
    }

    @Test void cancellationDuringInitializationCleansUpLateTemporaryFile() {
        doAnswer(call -> {
            var key = call.<ObjectKey>getArgument(0);
            var id = db.queryForObject("select upload_id from upload_session where object_key=?", String.class, key.key());
            uploads.cancel(id);
            return key.key();
        }).when(storage).initiate(any(), any());
        var id = start(5, 3);
        assertEquals(UploadStatus.ABORTED, uploads.progress(id).status());
        verify(storage, times(2)).abort(any(), any());
    }

    @Test void shuffledConcurrentPartsWithShortTail() throws Exception {
        int block = 8192;
        byte[] original = new byte[31 * block + 13];
        new Random(73).nextBytes(original);
        var id = start(original.length, block);
        var order = new ArrayList<Integer>();
        for (int i = 0; i < 32; i++) order.add(i);
        Collections.shuffle(order, new Random(34));
        try (var executor = Executors.newFixedThreadPool(12)) {
            var tasks = order.stream().map(i -> executor.submit(() -> uploads.write(id, i + 1,
                    new MockMultipartFile("file", Arrays.copyOfRange(original, i * block,
                            Math.min((i + 1) * block, original.length)))))).toList();
            for (var task : tasks) task.get(30, TimeUnit.SECONDS);
        }
        assertArrayEquals(original, remote);
        assertEquals(DigestUtils.sha256Hex(original), uploads.complete(id).getChecksum());
        verify(storage).complete(any(), any(), anyList(), anyString());
    }

    @Test void rejectsSameLengthTamperingWithoutAnOptionalWholeFileChecksum() {
        var id = start(5, 3);
        uploads.write(id, 1, new MockMultipartFile("file", "abc".getBytes()));
        remote[0] ^= 1;
        var failure = assertThrows(ApiException.class,
                () -> uploads.write(id, 2, new MockMultipartFile("file", "de".getBytes())));
        assertEquals(ErrorCode.CHECKSUM_MISMATCH, failure.getCode());
        assertEquals(UploadStatus.FAILED, uploads.progress(id).status());
        uploads.cancel(id);
        verify(storage).discardUpload(any());
    }

    @Test void databaseFailureAfterRenameRecoversWithoutAnotherRename() {
        var id = start(5, 3);
        uploads.write(id, 1, new MockMultipartFile("file", "abc".getBytes()));
        String key = db.queryForObject("select object_key from upload_session where upload_id=?", String.class, id);
        db.execute("alter table file_object add constraint fail_smb_register check (object_key <> '" + key + "')");
        try {
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> uploads.write(id, 2, new MockMultipartFile("file", "de".getBytes())));
            assertEquals(UploadStatus.RECOVERING, uploads.progress(id).status());
        } finally {
            db.execute("alter table file_object drop constraint fail_smb_register");
        }
        assertEquals(DigestUtils.sha256Hex("abcde"), uploads.complete(id).getChecksum());
        verify(storage).complete(any(), any(), anyList(), anyString());
        verify(storage, times(2)).openSequential(any(), eq(5L));
    }
}
