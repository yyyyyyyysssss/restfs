package io.restfs.support;

import io.restfs.api.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class Traffic {
    private final ResourcePolicies policies;
    private final Map<String, Meter> meters = new ConcurrentHashMap<>();
    private final Set<Path> volumes = new HashSet<>();

    Traffic(ResourcePolicies policies, @Value("${file.root}") String root,
            @Value("${restfs.upload.staging-directory:}") String staging,
            @Value("${spring.servlet.multipart.location:}") String multipart) {
        this.policies = policies;
        for (String dir : List.of(root, staging, multipart, System.getProperty("java.io.tmpdir")))
            if (!dir.isBlank()) volumes.add(Path.of(dir).toAbsolutePath());
    }

    static class Lane {
        final AtomicInteger active = new AtomicInteger();
        private long next;
        private boolean initialized;
        synchronized long reserve(long start, int bytes, int kib) {
            if (kib == 0) return start;
            // Windows may wake a short sleep a full scheduler tick late.
            // Preserve the timeline across small overruns, but never bank idle time.
            if (!initialized || start - next > 32_000_000L) next = start;
            next += (long)Math.ceil(bytes * 1e9 / (1024L * kib));
            initialized = true;
            return next;
        }
    }

    private static class Meter {
        final Lane up = new Lane(), down = new Lane();
        long window;
        int requests;
        synchronized boolean allow(int rps) {
            long now = System.nanoTime();
            if (requests == 0 || now - window >= 1_000_000_000L) {
                window = now;
                requests = 0;
            }
            return ++requests <= rps;
        }
    }

    private record Lease(Lane lane, int rate) {}

    final class Budget {
        final Map<String, Meter> scopes = new HashMap<>();
        final List<Lease> leases = new ArrayList<>();
        private ResourcePolicies.Policy node;
        int batch = 16384;
        boolean uploading;
        final long start = System.nanoTime();
        long checked;
        String storage;

        int uploadRate(String id) { return policies.get("storage:" + id).uploadKiB(); }
        boolean limitedDownloads() { return scopes.keySet().stream().anyMatch(k -> policies.get(k).downloads() > 0); }

        void include(String key) {
            if (scopes.containsKey(key)) return;
            var policy = policies.get(key);
            if (policy == ResourcePolicies.EMPTY) return;
            var meter = meters.computeIfAbsent(key, k -> new Meter());
            if (policy.rps() > 0 && !meter.allow(policy.rps())) reject();
            scopes.put(key, meter);
        }

        void acquire(String key, boolean upload) {
            include(key);
            var m = scopes.get(key);
            if (m == null) return;
            var p = policies.get(key);
            var lane = upload ? m.up : m.down;
            int cap = upload ? p.uploads() : p.downloads();
            int active = lane.active.incrementAndGet();
            int rate = upload ? p.uploadKiB() : p.downloadKiB();
            leases.add(new Lease(lane, rate));
            if (!upload && rate > 0) batch = (int)Math.min(batch, rate * 128L);
            if (cap > 0 && active > cap) reject();
        }

        void begin(String app, String storage, boolean upload, long size) {
            uploading = upload;
            this.storage = storage;
            if (upload) disk(size);
            acquire("node", upload);
            if (app != null) acquire("app:" + app, upload);
            if (storage != null) acquire("storage:" + storage, upload);
        }

        void close() {
            leases.forEach(l -> l.lane.active.decrementAndGet());
        }

        void disk(long bytes) {
            if (node == null) node = policies.get("node");
            if (node.freeMiB() == 0 && node.usedPercent() == 0) return;
            try {
                for (Path path : volumes) {
                    while (path != null && !Files.exists(path)) path = path.getParent();
                    if (path == null) throw new IOException();
                    var store = Files.getFileStore(path);
                    long remaining = store.getUsableSpace() - Math.max(0,bytes);
                    if (remaining < (node.freeMiB() << 20) || node.usedPercent() > 0 &&
                            remaining <= store.getTotalSpace() * ((100 - node.usedPercent()) / 100.0))
                        throw full();
                }
            } catch (IOException e) { throw full(); }
        }

        void pace(int n, boolean upload) throws IOException {
            if (n <= 0 || upload != uploading) return;
            if (leases.isEmpty() && node == null) return;
            if (upload && (checked += n) >= 1048576) {
                disk(n);
                checked = 0;
            }
            long now = System.nanoTime(), until = now;
            for (var l : leases) until = Math.max(until, l.lane.reserve(now,n,l.rate));
            pause(until);
        }
    }

    private static ApiException full() {
        RequestLog.reason("disk_full");
        return new ApiException(ErrorCode.DISK_FULL, "Local disk watermark reached");
    }
    private static void reject() {
        RequestLog.reason("rate_limited");
        throw new ApiException(ErrorCode.RATE_LIMITED, "Transfer or request limit reached");
    }
    private static void pause(long until) throws InterruptedIOException {
        try {
            long left;
            while ((left = until - System.nanoTime()) > 0) TimeUnit.NANOSECONDS.sleep(left);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    static Budget current() {
        var ctx = RequestLog.current();
        return ctx == null ? null : ctx.budget;
    }

    public static void api(HttpServletRequest req, String app, java.util.function.Supplier<String> storage) {
        var b = current();
        String uri = req.getRequestURI().substring(req.getContextPath().length());
        if (b == null || !uri.startsWith("/api/v1/") || uri.startsWith("/api/v1/admin/")) return;
        b.include("node");
        if (app != null) b.include("app:" + app);
        if (req.getMethod().equals("POST") && uri.equals("/api/v1/files") ||
                req.getMethod().equals("PUT") && uri.startsWith("/api/v1/uploads/")) {
            b.begin(app, storage.get(), true, req.getContentLengthLong());
        }
    }

    // Only unrestricted simple uploads can select their space inside the form.
    // Pinned parts and grant uploads were already paced at the socket.
    public static void destination(String storage, long size) {
        var b = current();
        if (b == null) return;
        if (storage.equals(b.storage)) return;
        b.acquire("storage:" + storage,true);
        var m = b.scopes.get("storage:" + storage);
        if (m == null) return;
        int rate = b.uploadRate(storage);
        if (rate == 0) return;
        try {
            long cursor = b.start;
            while (size > 0) {
                int n = (int)Math.min(size, 16384);
                cursor = m.up.reserve(cursor,n,rate);
                pause(cursor);
                size -= n;
            }
        } catch (InterruptedIOException ex) {
            throw new ApiException(ErrorCode.REQUEST_TIMEOUT,"Interrupted upload");
        }
    }

    public static void initiate(String storage) {
        var b = current();
        if (b != null) {
            b.include("storage:" + storage);
            b.disk(0);
        }
    }

    public static void diskCheck(long bytes) {
        var b = current();
        if (b != null) b.disk(bytes);
    }

    public static void direct(String storage, long bytes) {
        var b = current();
        if (b != null) {
            b.begin(null,storage,true,bytes);
        }
    }

    public static boolean download(String app, String storage) {
        var b = current();
        if (b == null) return false;
        b.begin(app,storage,false,0);
        return b.limitedDownloads() || b.leases.stream().anyMatch(l -> l.rate > 0);
    }

    public static void dav(String app, String storage, HttpServletRequest req) {
        var b = current();
        if (b == null) return;
        b.include("node");
        b.include("app:" + app);
        if (storage != null) b.include("storage:" + storage);
        switch (req.getMethod()) {
            case "GET" -> b.begin(app,storage,false,0);
            case "PUT" -> b.begin(app,storage,true,req.getContentLengthLong());
            case "COPY","MOVE","MKCOL" -> b.disk(0);
        }
    }
}
