package io.restfs.support;

import io.restfs.api.*;
import io.restfs.storage.StorageBrowser;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

@RestController
@RequestMapping("/api/v1/admin/resources")
@RequiredArgsConstructor
public class ResourcePolicies {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private volatile Map<String, Policy> snapshot;

    public record Policy(int uploadKiB, int downloadKiB, int uploads, int downloads, int rps,
                         long quotaMiB, int maxFiles, long freeMiB, int usedPercent,
                         String davScope, String folder, boolean denyDelete, boolean denyMove,
                         boolean denyOverwrite, boolean denyCopy) {
        public Policy {
            davScope = Objects.requireNonNullElse(davScope, "FULL");
            folder = Objects.requireNonNullElse(folder, "").strip();
            if (uploadKiB < 0 || downloadKiB < 0 || uploads < 0 || downloads < 0 || rps < 0 ||
                    maxFiles < 0 || quotaMiB < 0 || quotaMiB > Long.MAX_VALUE >> 20 ||
                    freeMiB < 0 || freeMiB > Long.MAX_VALUE >> 20 || usedPercent < 0 || usedPercent > 100 ||
                    !Set.of("FULL","APP","CUSTOM").contains(davScope)) throw ApiException.invalid("Invalid resource limits");
            if ("CUSTOM".equals(davScope)) {
                if (folder.isEmpty()) throw ApiException.invalid("Folder required");
                StorageBrowser.validate(folder);
            } else folder = "";
        }
        public String prefix(String id) {
            return switch (davScope) {
                case "APP" -> "dav-" + id;
                case "CUSTOM" -> folder;
                default -> "";
            };
        }
        public boolean permits(String method) {
            return switch (method) {
                case "DELETE" -> !denyDelete;
                case "MOVE" -> !denyMove;
                case "COPY" -> !denyCopy;
                default -> true;
            };
        }
    }
    static final Policy EMPTY = new Policy(0,0,0,0,0,0,0,0,0,null,null,false,false,false,false);

    // Older policy snapshots can omit newly added fields.
    private Policy decode(String value) {
        return json.readerFor(Policy.class)
                .without(tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .readValue(value);
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    public synchronized void refresh() {
        var map = new HashMap<String, Policy>();
        db.query("SELECT scope_key, settings FROM resource_policy", rs -> {
            map.put(rs.getString(1), decode(rs.getString(2)));
        });
        snapshot = Map.copyOf(map);
    }

    public Policy get(String scope) {
        if (snapshot == null) refresh();
        return snapshot.getOrDefault(scope, EMPTY);
    }

    public record UploadHint(long uploadRateLimit, int maxParallelUploads) {}

    // Only expose the effective ceilings, never backend identifiers or other tenants.
    public UploadHint uploadHint(String appId, String storageId) {
        var node = get("node");
        var app = appId == null ? EMPTY : get("app:" + appId);
        var storage = get("storage:" + storageId);
        return new UploadHint(1024L * lowest(node.uploadKiB(), app.uploadKiB(), storage.uploadKiB()),
                lowest(node.uploads(), app.uploads(), storage.uploads()));
    }

    private static int lowest(int... values) {
        return Arrays.stream(values).filter(v -> v > 0).min().orElse(0);
    }

    @GetMapping("/upload-hint")
    UploadHint directHint(@RequestParam String storageId) {
        return uploadHint(null, storageId);
    }

    public record Usage(long bytes, long files, long pendingBytes, long pendingFiles) {}
    public record View(Policy policy, Usage usage) {}

    private Usage usage(String id) {
        return db.queryForObject("""
                SELECT f.used_bytes, f.files, u.reserved_bytes, u.pending
                FROM (SELECT COALESCE(SUM(file_size),0) AS used_bytes, COUNT(*) AS files
                      FROM file_object WHERE app_id=? AND external_path IS NULL) f
                CROSS JOIN (SELECT COALESCE(SUM(total_size),0) AS reserved_bytes, COUNT(*) AS pending
                            FROM upload_session WHERE app_id=? AND status NOT IN ('COMPLETED','ABORTED','EXPIRED')) u
                """, (rs,n) -> new Usage(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4)), id,id);
    }

    // Serialize admissions on the app row. No locks are held during network I/O.
    public void lockApp(String id) {
        db.update("UPDATE app SET app_id=app_id WHERE app_id=?", id);
    }

    public void checkQuota(String id) {
        var row = db.queryForList("SELECT settings FROM resource_policy WHERE scope_key=?", String.class, "app:" + id);
        if (row.isEmpty()) return;
        var p = decode(row.getFirst());
        if (p.quotaMiB == 0 && p.maxFiles == 0) return;
        var u = usage(id);
        if (p.quotaMiB > 0 && u.bytes > (p.quotaMiB << 20) - u.pendingBytes ||
                p.maxFiles > 0 && u.files > p.maxFiles - u.pendingFiles)
            throw new ApiException(ErrorCode.QUOTA_EXCEEDED, "Application quota exceeded");
    }

    private String key(String kind, String id) {
        if (kind.equals("node") && id.isEmpty()) return kind;
        String query = switch (kind) {
            case "app" -> "SELECT app_id FROM app WHERE app_id=?";
            case "storage" -> "SELECT storage_id FROM storage_instance WHERE storage_id=?";
            default -> throw ApiException.invalid("Unknown scope");
        };
        if (!db.queryForList(query,String.class,id).contains(id)) throw ApiException.invalid("Unknown resource");
        return kind + ":" + id;
    }

    @GetMapping("/{kind}")
    View read(@PathVariable String kind, @RequestParam(defaultValue="") String id) {
        return new View(get(key(kind,id)), kind.equals("app") ? usage(id) : null);
    }

    @PutMapping("/{kind}")
    synchronized View save(@PathVariable String kind, @RequestParam(defaultValue="") String id, @RequestBody Policy policy) {
        tx.executeWithoutResult(status -> {
            if (kind.equals("app")) lockApp(id);
            var key = key(kind,id);
            db.update("DELETE FROM resource_policy WHERE scope_key=?", key);
            db.update("INSERT INTO resource_policy(scope_key,settings) VALUES (?,?)", key, json.writeValueAsString(policy));
        });
        refresh();
        return read(kind,id);
    }
}
