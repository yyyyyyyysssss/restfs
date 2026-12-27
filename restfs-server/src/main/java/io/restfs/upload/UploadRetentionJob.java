package io.restfs.upload;

import io.restfs.support.JobLog;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.restfs.storage.Buckets;
import io.restfs.storage.StorageRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.concurrent.locks.ReentrantLock;

import static io.restfs.upload.UploadStatus.*;

@Component
@ConditionalOnProperty(name = "restfs.retention.enabled", matchIfMissing = true)
@RequiredArgsConstructor
public class UploadRetentionJob {
    // SQLite obtains the writer lock at BEGIN IMMEDIATE instead of SELECT FOR UPDATE.
    @Value("${restfs.db.type:mysql}")
    private DbType dbType;

    private final UploadSessionMapper sessions;
    private final UploadPartMapper parts;
    private final TransactionTemplate tx;
    private final StorageRegistry registry;
    private final Buckets buckets;
    private final UploadGrantMapper grants;

    @Value("${restfs.cleanup.retention:7d}")
    private Duration retention;
    private final io.restfs.support.Maintenance maintenance;
    private final ReentrantLock running = new ReentrantLock();
    @Value("${restfs.retention.batch-size:500}")
    private int batch;

    @Scheduled(fixedRateString = "${restfs.retention.interval:1h}", initialDelayString = "${restfs.retention.interval:1h}")
    public void run() {
        if (maintenance.stopping() || !running.tryLock()) return;
        var job = new JobLog("retention");
        try {
            for (int round = 0; round < 20; round++) {
                if (maintenance.stopping()) return;
                int expired = grants.deleteExpired(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1), batch);
                job.processed(expired);
                if (expired < batch) break;
            }
            var cutoff = LocalDateTime.now(ZoneOffset.UTC).minus(retention);
            for (var state : new UploadStatus[]{COMPLETED, ABORTED, EXPIRED}) {
                if (maintenance.stopping()) return;
                for (int round = 0; round < 20; round++) {
                    if (maintenance.stopping()) return;
                    int removed = tx.execute(status -> removeBatch(state, cutoff));
                    job.processed(removed);
                    if (removed == 0 || removed < batch) break;
                }
            }
        } catch (RuntimeException ex) {
            maintenance.count("retention", "error");
            job.failure(ex, true);
        } finally {
            running.unlock();
            job.close();
        }
    }

    private int removeBatch(UploadStatus state, LocalDateTime cutoff) {
        var ids = sessions.selectList(Wrappers.lambdaQuery(UploadSession.class)
                .select(UploadSession::getId)
                .eq(UploadSession::getStatus, state).lt(UploadSession::getUpdatedAt, cutoff)
                .in(UploadSession::getStorageId, registry.ids())
                .in(UploadSession::getBucketName, buckets.names())
                .orderByAsc(UploadSession::getUpdatedAt).last("LIMIT " + batch
                        + (dbType == DbType.SQLITE ? "" : " FOR UPDATE")))
                .stream().map(UploadSession::getId).toList();
        if (ids.isEmpty()) return 0;
        parts.delete(Wrappers.lambdaQuery(UploadPart.class).in(UploadPart::getTaskId, ids));
        return sessions.delete(Wrappers.lambdaQuery(UploadSession.class).in(UploadSession::getId, ids));
    }
}
