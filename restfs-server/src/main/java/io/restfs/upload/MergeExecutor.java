package io.restfs.upload;

import io.restfs.support.JobLog;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.*;

@Component
@Slf4j
final class MergeExecutor {
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor renewals = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("merge-lease-", 0).factory());

    MergeExecutor(io.micrometer.core.instrument.MeterRegistry meters, @Value("${restfs.upload.merge-workers:4}") int concurrency) {
        workers = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256), Thread.ofVirtual().name("merge-", 0).factory(),
                new ThreadPoolExecutor.CallerRunsPolicy());
        renewals.setRemoveOnCancelPolicy(true);
        meters.gauge("restfs.merge.queued", workers, pool -> pool.getQueue().size());
        meters.gauge("restfs.merge.active", workers, ThreadPoolExecutor::getActiveCount);
    }

    void submit(String id, Runnable operation) {
        String origin = org.slf4j.MDC.get("rid");
        workers.execute(() -> {
            try (var job = new JobLog("merge", origin)) {
                job.resource(id);
                job.processed(1);
                try { operation.run(); }
                catch (RuntimeException ex) { job.failure(ex, false); }
            }
        });
    }

    ScheduledFuture<?> heartbeat(String id, Duration lease, Runnable renew) {
        long interval = Math.max(1, lease.toMillis() / 3);
        return renewals.scheduleWithFixedDelay(() -> {
            try {
                renew.run();
            } catch (RuntimeException ex) {
                log.warn("merge.renew_failed uploadRef={} error={}", io.restfs.support.RequestLog.reference(id),
                        io.restfs.support.RequestLog.diagnostic(ex));
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(40, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException ex) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            renewals.shutdownNow();
        }
    }
}
