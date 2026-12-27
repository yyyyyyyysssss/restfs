package io.restfs.storage;

import lombok.RequiredArgsConstructor;
import io.restfs.support.JobLog;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "restfs.storage.refresh-enabled", havingValue = "true")
class StorageRefreshJob {
    private final StorageRegistry registry;

    @Scheduled(fixedDelayString = "${restfs.storage.refresh-interval:30s}",
               initialDelayString = "${restfs.storage.refresh-interval:30s}")
    void refresh() {
        try (var job = new JobLog("storage.refresh")) {
            try { if (registry.refresh()) job.processed(1); }
            catch (RuntimeException failure) { job.failure(failure, true); }
        }
    }
}
