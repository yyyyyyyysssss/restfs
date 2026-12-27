package io.restfs.upload;

import io.restfs.support.JobLog;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.restfs.file.FileService;
import io.restfs.storage.Buckets;
import io.restfs.storage.StorageRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.concurrent.locks.ReentrantLock;

import static io.restfs.upload.UploadStatus.*;

@Component
@ConditionalOnProperty(name = "restfs.cleanup.enabled", matchIfMissing = true)
@RequiredArgsConstructor
public class UploadCleanupJob {
    private final UploadSessionMapper sessions;
    private final UploadService uploads;
    private final StorageRegistry registry;
    private final Buckets buckets;

    private final FileService files;
    @Value("${restfs.upload.expiration:24h}")
    private Duration expiration;
    private final io.restfs.support.Maintenance maintenance;
    private final ReentrantLock running = new ReentrantLock();
    @Value("${restfs.cleanup.batch-size:100}")
    private int batch;

    @Scheduled(fixedRateString = "${restfs.cleanup.interval:5m}", initialDelayString = "${restfs.cleanup.interval:5m}")
    public void run() {
        if (maintenance.stopping() || !running.tryLock()) return;
        var job = new JobLog("cleanup");
        try {
            var now = LocalDateTime.now(ZoneOffset.UTC);
            for (var state : new UploadStatus[]{ABORTING, EXPIRING, PENDING, UPLOADING, FAILED}) {
                if (maintenance.stopping()) return;
                cleanSessions(state, now, job);
            }
            for (var file : files.abandoned(now.minus(expiration), batch)) {
                if (maintenance.stopping()) return;
                try {
                    job.processed(1);
                    files.discard(file);
                } catch (RuntimeException ex) {
                    maintenance.count("cleanup", "error");
                    job.failure(ex, true);
                }
            }
            for (String id : files.pendingDeletes(batch)) {
                if (maintenance.stopping()) return;
                try {
                    job.processed(1);
                    files.delete(id);
                } catch (RuntimeException ex) {
                    maintenance.count("cleanup", "error");
                    job.failure(ex, true);
                }
            }
        } catch (RuntimeException ex) {
            maintenance.count("cleanup", "error");
            job.failure(ex, true);
        } finally {
            running.unlock();
            job.close();
        }
    }

    private void cleanSessions(UploadStatus state, LocalDateTime now, JobLog job) {
        var query = Wrappers.lambdaQuery(UploadSession.class)
                .select(UploadSession::getUploadId)
                .eq(UploadSession::getStatus, state)
                .in(UploadSession::getStorageId, registry.ids())
                .in(UploadSession::getBucketName, buckets.names());
        if (state == ABORTING || state == EXPIRING) {
            query.le(UploadSession::getUpdatedAt, now).orderByAsc(UploadSession::getUpdatedAt);
        } else {
            query.le(UploadSession::getExpiresAt, now).orderByAsc(UploadSession::getExpiresAt);
            if (state == UPLOADING) query.apply("uploaded_parts < total_parts");
        }
        for (var task : sessions.selectList(query.last("LIMIT " + batch))) {
            if (maintenance.stopping()) return;
            try {
                job.processed(1);
                uploads.terminate(task.getUploadId(), state != ABORTING);
            } catch (RuntimeException ex) {
                maintenance.count("cleanup", "error");
                job.failure(ex, true);
            }
        }
    }
}
