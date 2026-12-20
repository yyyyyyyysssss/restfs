package io.restfs.auth;

import io.micrometer.core.instrument.MeterRegistry;
import io.restfs.storage.*;
import io.restfs.upload.UploadService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
class ConsoleStats {
    private final JdbcTemplate db;
    private final Buckets buckets;
    private final StorageRegistry storage;
    private final MeterRegistry meters;
    private final UploadService uploads;

    @GetMapping("/storage-config")
    Map<String,Object> types() {
        return Map.of("storageIds",storage.ids(),"instanceBuckets",storage.bucketMap(),"defaultStorageId",storage.defaultStorageId(),"buckets",buckets.names(),
                "defaultBucket",buckets.resolve(null),"limits",uploads.capabilities());
    }

    @GetMapping("/buckets")
    Set<String> buckets() { return buckets.names(); }

    private Instant refreshed = Instant.EPOCH;
    private Map<String,Object> snapshot;

    @GetMapping("/overview")
    synchronized Map<String,Object> overview() {
        if (snapshot != null && refreshed.plusSeconds(60).isAfter(Instant.now())) return snapshot;
        var day = LocalDate.now(ZoneOffset.UTC);
        var groups = db.queryForList("""
                SELECT app_id,storage_id,bucket_name, COUNT(*) AS files, SUM(file_size) AS bytes,
                    SUM(CASE WHEN created_at>=? THEN 1 ELSE 0 END) AS today
                FROM file_object WHERE status='READY' GROUP BY app_id,storage_id,bucket_name
                """,day.atStartOfDay());
        var daily = db.queryForList("""
                SELECT CAST(created_at AS DATE) AS dt, COUNT(*) AS files, SUM(file_size) AS bytes
                FROM file_object WHERE status='READY' AND created_at>=?
                GROUP BY CAST(created_at AS DATE) ORDER BY dt
                """,day.minusDays(29).atStartOfDay());
        var kinds = db.queryForList("""
                SELECT CASE WHEN content_type LIKE 'image/%' THEN 'image'
                    WHEN content_type LIKE 'audio/%' THEN 'audio' WHEN content_type LIKE 'video/%' THEN 'video'
                    WHEN content_type LIKE 'text/%' OR content_type LIKE 'application/pdf%' OR content_type LIKE 'application/vnd.%'
                      OR content_type LIKE 'application/msword%' THEN 'document' ELSE 'other' END AS kind,
                    COUNT(*) AS files, SUM(file_size) AS bytes FROM file_object WHERE status='READY' GROUP BY 1
                """);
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
