package io.restfs.file;

import io.restfs.support.JobLog;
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
import java.io.InputStream;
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

    // The run lock permits only one background read per instance.
    private static final class Read {
        final String fileId;
        volatile boolean cancelled;
        volatile InputStream stream;

        Read(String fileId) { this.fileId = fileId; }
    }
    private volatile Read active;

    void cancel(String fileId) {
        var read = active;
        if (read == null || !fileId.equals(read.fileId)) return;
        read.cancelled = true;
        var stream = read.stream;
        if (stream == null) return;
        try {
            stream.close(); // An incomplete S3 response is aborted, not drained.
        } catch (IOException | RuntimeException ex) {
            log.warn("checksum.close_failed error={}", io.restfs.support.RequestLog.diagnostic(ex));
        }
    }

    @Value("${restfs.upload.lease:15m}")
    private Duration lease;
    @Value("${restfs.checksum.batch-size:10}")
    private int batch;

    // Independent of optional upload cleanup. A non-null due time survives crashes and doubles as a retry lease.
    @Scheduled(fixedRateString = "${restfs.checksum.interval:10s}", initialDelayString = "${restfs.checksum.interval:10s}")
    public void run() {
        // Fixed rate uses a virtual thread instead of monopolizing the fixed-delay cleanup scheduler.
        if (maintenance.stopping() || !running.tryLock()) return;
        var job = new JobLog("checksum");
        try {
            processBatch(job);
        } catch (RuntimeException ex) {
            maintenance.count("checksum", "error");
            job.failure(ex, true);
        } finally {
            running.unlock();
            job.close();
        }
    }

    private void processBatch(JobLog job) {
        var due = files.selectList(Wrappers.lambdaQuery(FileObject.class)
                .eq(FileObject::getStatus, FileStatus.READY).isNull(FileObject::getChecksum)
                .le(FileObject::getChecksumDueAt, LocalDateTime.now(ZoneOffset.UTC))
                .in(FileObject::getStorageId, registry.ids()).in(FileObject::getBucketName, buckets.names())
                .orderByAsc(FileObject::getChecksumDueAt).last("LIMIT " + batch));
        for (var file : due) {
            if (maintenance.stopping()) return;
            job.processed(1);
            var read = new Read(file.getFileId());
            active = read;
            try {
                compute(file, read);
            } catch (IOException | RuntimeException ex) {
                if (read.cancelled) continue;
                maintenance.count("checksum", "error");
                job.failure(ex, true);
            } finally {
                active = null;
            }
        }
    }

    private void compute(FileObject file, Read read) throws IOException {
        var until = LocalDateTime.now(ZoneOffset.UTC).plus(lease).truncatedTo(ChronoUnit.MILLIS);
        int claimed = files.update(Wrappers.lambdaUpdate(FileObject.class)
                .eq(FileObject::getId, file.getId()).eq(FileObject::getStatus, FileStatus.READY)
                .isNull(FileObject::getChecksum).eq(FileObject::getChecksumDueAt, file.getChecksumDueAt())
                .set(FileObject::getChecksumDueAt, until));
        if (claimed == 0 || read.cancelled) return;

        var digest = DigestUtils.getSha256Digest();
        var storage = registry.require(file.getStorageId());
        try (var in = storage.openSequential(file.location(), file.getFileSize())) {
            read.stream = in;
            byte[] buffer = new byte[64 * 1024];
            long size = 0;
            long checked = System.nanoTime();
            while (!read.cancelled) {
                int n = in.read(buffer);
                if (n < 0) break;
                digest.update(buffer, 0, n);
                size += n;
                // Deletion may have been requested on a different server.
                if (System.nanoTime() - checked >= Duration.ofSeconds(2).toNanos()) {
                    if (!files.exists(Wrappers.lambdaQuery(FileObject.class)
                            .eq(FileObject::getId, file.getId()).eq(FileObject::getStatus, FileStatus.READY)
                            .eq(FileObject::getChecksumDueAt, until))) return;
                    checked = System.nanoTime();
                }
            }
            if (read.cancelled) return;
            if (size != file.getFileSize()) throw new EOFException("Incomplete checksum read");
        }
        files.update(Wrappers.lambdaUpdate(FileObject.class)
                .eq(FileObject::getId, file.getId()).eq(FileObject::getStatus, FileStatus.READY)
                .isNull(FileObject::getChecksum).eq(FileObject::getChecksumDueAt, until)
                .set(FileObject::getChecksum, HexFormat.of().formatHex(digest.digest()))
                .set(FileObject::getChecksumDueAt, null).set(FileObject::getUpdatedAt, LocalDateTime.now(ZoneOffset.UTC)));
    }
}
