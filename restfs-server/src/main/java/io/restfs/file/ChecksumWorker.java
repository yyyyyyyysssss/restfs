package io.restfs.file;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.restfs.storage.Buckets;
import io.restfs.storage.StorageRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.concurrent.locks.ReentrantLock;

@Component
@RequiredArgsConstructor
@Slf4j
public class ChecksumWorker {
    private final io.restfs.support.Maintenance maintenance;
    private final ReentrantLock running = new ReentrantLock();
    private final FileObjectMapper files;
    private final StorageRegistry registry;
    private final Buckets buckets;

    @Value("${restfs.upload.lease:15m}")
    private Duration lease;
    @Value("${restfs.checksum.batch-size:10}")
    private int batch;

    // Independent of optional upload cleanup. A non-null due time survives crashes and doubles as a retry lease.
    @Scheduled(fixedRateString = "${restfs.checksum.interval:10s}", initialDelayString = "${restfs.checksum.interval:10s}")
    public void run() {
        // Fixed rate uses a virtual thread instead of monopolizing the fixed-delay cleanup scheduler.
        if (maintenance.stopping() || !running.tryLock()) return;
        try {
            processBatch();
        } catch (RuntimeException ex) {
            maintenance.count("checksum", "error");
            throw ex;
        } finally {
            running.unlock();
        }
    }

    private void processBatch() {
        var due = files.selectList(Wrappers.lambdaQuery(FileObject.class)
                .eq(FileObject::getStatus, FileStatus.READY).isNull(FileObject::getChecksum)
                .le(FileObject::getChecksumDueAt, LocalDateTime.now(ZoneOffset.UTC))
                .in(FileObject::getStorageId, registry.ids()).in(FileObject::getBucketName, buckets.names())
                .orderByAsc(FileObject::getChecksumDueAt).last("LIMIT " + batch));
        for (var file : due) {
            if (maintenance.stopping()) return;
            try {
                compute(file);
            } catch (IOException | RuntimeException ex) {
                maintenance.count("checksum", "error");
                log.warn("Checksum will retry after lease expiry for {}", file.getFileId(), ex);
            }
        }
    }

    private void compute(FileObject file) throws IOException {
        var until = LocalDateTime.now(ZoneOffset.UTC).plus(lease).truncatedTo(ChronoUnit.MILLIS);
        int claimed = files.update(Wrappers.lambdaUpdate(FileObject.class)
                .eq(FileObject::getId, file.getId()).eq(FileObject::getStatus, FileStatus.READY)
                .isNull(FileObject::getChecksum).eq(FileObject::getChecksumDueAt, file.getChecksumDueAt())
                .set(FileObject::getChecksumDueAt, until));
        if (claimed == 0) return;

        var digest = DigestUtils.getSha256Digest();
        var storage = registry.require(file.getStorageId());
        try (var in = new DigestInputStream(storage.openSequential(file.location(), file.getFileSize()), digest)) {
            if (in.transferTo(OutputStream.nullOutputStream()) != file.getFileSize()) {
                throw new EOFException("Incomplete checksum read");
            }
        }
        files.update(Wrappers.lambdaUpdate(FileObject.class)
                .eq(FileObject::getId, file.getId()).eq(FileObject::getStatus, FileStatus.READY)
                .isNull(FileObject::getChecksum).eq(FileObject::getChecksumDueAt, until)
                .set(FileObject::getChecksum, HexFormat.of().formatHex(digest.digest()))
                .set(FileObject::getChecksumDueAt, null).set(FileObject::getUpdatedAt, LocalDateTime.now(ZoneOffset.UTC)));
    }
}
