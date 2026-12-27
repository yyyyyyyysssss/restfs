package io.restfs.upload;

import io.restfs.support.JobLog;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
@ConditionalOnProperty(name = "restfs.recovery.enabled", matchIfMissing = true)
@RequiredArgsConstructor
public class UploadRecoveryJob {
    private final UploadSessionMapper sessions;
    private final UploadService uploads;
    private final StorageRegistry registry;
    private final Buckets buckets;

    private final MergeExecutor merges;
    private final io.restfs.support.Maintenance maintenance;
    private final ReentrantLock running = new ReentrantLock();
    @Value("${restfs.recovery.batch-size:50}")
    private int batch;

    @Scheduled(fixedRateString = "${restfs.recovery.interval:30s}", initialDelayString = "${restfs.recovery.interval:30s}")
    public void run() {
        if (maintenance.stopping() || !running.tryLock()) return;
        var job = new JobLog("recovery");
        try {
            var now = LocalDateTime.now(ZoneOffset.UTC);
            for (var state : new UploadStatus[]{MERGING, RECOVERING, UPLOADING}) {
                if (maintenance.stopping()) return;
                var query = Wrappers.lambdaQuery(UploadSession.class)
                        .select(UploadSession::getUploadId)
                        .eq(UploadSession::getStatus, state)
                        .in(UploadSession::getStorageId, registry.ids())
                        .in(UploadSession::getBucketName, buckets.names());
                if (state == UPLOADING) {
                    query.lt(UploadSession::getUpdatedAt, now.minusSeconds(30))
                            .apply("uploaded_parts = total_parts").orderByAsc(UploadSession::getUpdatedAt);
                } else {
                    query.le(UploadSession::getLeaseUntil, now).orderByAsc(UploadSession::getLeaseUntil);
                }
                for (var task : sessions.selectList(query.last("LIMIT " + batch))) {
                    if (maintenance.stopping()) return;
                    String id = task.getUploadId();
                    job.processed(1);
                    maintenance.count("recovery", "submitted");
                    merges.submit(id, () -> uploads.complete(id));
                }
            }
        } catch (RuntimeException ex) {
            maintenance.count("recovery", "error");
            job.failure(ex, true);
        } finally {
            running.unlock();
            job.close();
        }
    }
}
