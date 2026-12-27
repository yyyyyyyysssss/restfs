package io.restfs.auth;

import io.micrometer.core.instrument.MeterRegistry;
import io.restfs.storage.*;
import io.restfs.upload.UploadService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
class ConsoleStats {
    private final ConsoleMapper queries;
    private final Buckets buckets;
    private final StorageRegistry storage;
    private final MeterRegistry meters;
    private final UploadService uploads;

    @GetMapping("/storage-config")
    Map<String,Object> types() {
        return Map.of("storageIds",storage.ids(),"instanceBuckets",storage.bucketMap(),"defaultStorageId",Objects.toString(storage.defaultStorageId(),""),"buckets",buckets.names(),
                "defaultBucket",storage.defaultStorageId() == null ? "" : buckets.resolve(null),"limits",uploads.capabilities());
    }

    @GetMapping("/buckets")
    Set<String> buckets() { return buckets.names(); }

    private Instant refreshed = Instant.EPOCH;
    private Map<String,Object> snapshot;

    @GetMapping("/overview")
    synchronized Map<String,Object> overview() {
        if (snapshot != null && refreshed.plusSeconds(60).isAfter(Instant.now())) return snapshot;
        var day = LocalDate.now(ZoneOffset.UTC);
        var groups = queries.groups(day.atStartOfDay());
        var daily = queries.daily(day.minusDays(29).atStartOfDay());
        var kinds = queries.kinds();
        refreshed = Instant.now();
        snapshot = Map.of("groups",groups,"daily",daily,"kinds",kinds,"refreshed",refreshed);
        return snapshot;
    }

    @GetMapping("/metrics")
    Map<String,Object> metrics() {
        var results = new LinkedHashMap<String,Object>();
        for (String name : List.of("http.server.requests","restfs.upload.part","restfs.upload.merge",
                "restfs.storage.upload","restfs.thumbnail.generate")) {
            long count = 0;
            double total = 0;
            for (var timer : meters.find(name).timers()) {
                count += timer.count();
                total += timer.totalTime(TimeUnit.MILLISECONDS);
            }
            results.put(name, Map.of("count",count,"meanMs",count == 0 ? 0 : total / count));
        }
        var runtime = Runtime.getRuntime();
        return Map.of("timers",results,"heap",runtime.totalMemory()-runtime.freeMemory(),
                "maxHeap",runtime.maxMemory(),"uptime",java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime());
    }
}
