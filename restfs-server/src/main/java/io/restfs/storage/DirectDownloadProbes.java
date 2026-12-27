package io.restfs.storage;

import io.restfs.support.JobLog;
import io.restfs.api.ApiException;
import io.restfs.support.SecureRandomUtils;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/** The browser receives a short GET capability, never a delete capability or a user object. */
@Component
@RequiredArgsConstructor
@Slf4j
final class DirectDownloadProbes {
    record Ticket(String id, URI url, String payload) {
        @Override public String toString() { return "Direct download probe [redacted]"; }
    }
    private record Pending(S3StorageProvider client, S3StorageProvider.ProbeObject object, Instant deadline) {}
    private final StorageRegistry registry;
    private final Semaphore capacity = new Semaphore(16);
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();

    Ticket start(StorageRegistry.Input input) {
        if (!capacity.tryAcquire()) throw ApiException.conflict("Too many active download probes");
        String id = SecureRandomUtils.newId();
        S3StorageProvider client = null;
        boolean registered = false;
        try {
            client = registry.directTestClient(input);
            var object = client.createProbe(input.config().buckets().getFirst());
            Instant deadline = Instant.now().plusSeconds(90);
            pending.put(id, new Pending(client, object, deadline));
            registered = true;
            var request = new StorageProvider.Download(new ObjectKey(object.bucket(), object.key()),
                    "application/octet-stream", "attachment", deadline);
            var url = client.redirect(request).orElseThrow(() -> new StorageException("Unable to sign probe"));
            return new Ticket(id, url, object.payload());
        } catch (RuntimeException e) {
            if (registered) {
                try { finish(id); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            } else {
                capacity.release();
                if (client != null) client.close();
            }
            throw e;
        }
    }

    void finish(String id) {
        var probe = pending.remove(id);
        if (probe == null) return;
        boolean retained = false;
        try {
            probe.client.deleteProbe(probe.object);
        } catch (RuntimeException failure) {
            if (Instant.now().isBefore(probe.deadline.plusSeconds(120))) {
                retained = true;
                pending.put(id, probe);
                throw failure;
            }
            log.warn("S3 probe expired before cleanup error={}", failure.getClass().getSimpleName());
            throw failure;
        } finally {
            if (!retained) {
                capacity.release();
                probe.client.close();
            }
        }
    }

    @Scheduled(fixedDelay = 30000)
    void expire() { clean(false); }

    @PreDestroy void close() { clean(true); }

    private void clean(boolean shutdown) {
        try (var job = new JobLog("probe.cleanup")) {
            clean(shutdown, job);
        }
    }

    private void clean(boolean shutdown, JobLog job) {
        pending.forEach((id, probe) -> {
            if (!shutdown && Instant.now().isBefore(probe.deadline)) return;
            job.processed(1);
            try { finish(id); }
            catch (RuntimeException failure) {
                if (shutdown && pending.remove(id, probe)) probe.client.close();
                job.failure(failure, !shutdown && pending.containsKey(id));
            }
        });
    }
}
