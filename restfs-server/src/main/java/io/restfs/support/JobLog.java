package io.restfs.support;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import java.util.UUID;

/** Per invocation, including when the merge pool runs work on the caller thread. */
@Slf4j
public final class JobLog implements AutoCloseable {
    private final String job;
    private final String id = UUID.randomUUID().toString();
    private final String previous = MDC.get("jobRunId");
    private final long start = System.nanoTime();
    private final String origin;
    private int processed, failed, retried;
    private String failure;
    private String resource;

    public JobLog(String job) { this(job, MDC.get("rid")); }

    public JobLog(String job, String origin) {
        this.job = job;
        this.origin = origin;
        MDC.put("jobRunId", id);
    }

    public void processed(int count) { processed += count; }
    public void resource(String id) { resource = RequestLog.reference(id); }

    public void failure(Throwable ex, boolean retry) {
        failed++;
        if (retry) retried++;
        if (failure == null) failure = RequestLog.diagnostic(ex);
    }

    @Override public void close() {
        try {
            if (processed == 0 && failed == 0) return;
            var event = failed > 0 ? log.atWarn() : log.atInfo();
            event.log("job.complete job={} jobRunId={} processed={} failed={} retryPending={} durationMs={}{}{}{}",
                    job, id, processed, failed, retried, (System.nanoTime() - start) / 1_000_000,
                    resource == null ? "" : " resourceRef=" + resource,
                    origin == null ? "" : " originRid=" + origin, failure == null ? "" : " error=" + failure);
        } finally {
            if (previous == null) MDC.remove("jobRunId"); else MDC.put("jobRunId", previous);
        }
    }
}
