package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.file.FileVisibility;
import io.restfs.storage.StorageRegistry;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.transaction.support.TransactionTemplate;
import io.restfs.support.SecureRandomUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

@Component
final class AppRegistry {
    enum Status { ACTIVE, DISABLED }
    enum Permission { UPLOAD, GRANT, READ, CHECK, DELETE, SIGN, PUBLIC, MONITOR }

    record Location(@NotBlank String storageId, @NotBlank String bucket, @NotBlank @Size(max=128) String name) {}
    record App(String id, byte[] secret, Set<Permission> permissions, List<Location> locations,
               FileVisibility visibility, long maxSize, long loadedAt) {
        boolean allows(String storage, String bucket) {
            return locations.stream().anyMatch(l -> l.storageId().equals(storage) && l.bucket().equals(bucket));
        }
    }

    private final JdbcTemplate db;
    private final byte[] master;
    private final Map<String, App> cache = Collections.synchronizedMap(new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, App> entry) {
            return size() > 1024;
        }
    });

    AppRegistry(JdbcTemplate db, @Value("${restfs.auth.master-key}") String master) {
        this.db = db;
        this.master = AppSecrets.key(master);
    }

    private static Set<String> csv(String value) {
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    record Credentials(String appId, String appSecret) {
        @Override public String toString() { return "Credentials[appId=" + appId + "]"; }
    }

    @org.springframework.beans.factory.annotation.Autowired
    void initialize(StorageRegistry storage, TransactionTemplate tx,
                    @Value("${restfs.upload.max-size:10737418240}") long maxSize) {
        if (db.queryForObject("SELECT COUNT(*) FROM app", Integer.class) != 0) return;
        String id = storage.defaultStorageId();
        String bucket = storage.bucket(id, null);
        tx.executeWithoutResult(status -> insert("个人空间",
                Set.of(Permission.UPLOAD, Permission.READ, Permission.GRANT, Permission.SIGN, Permission.CHECK),
                List.of(new Location(id, bucket, id + " / " + bucket)), FileVisibility.PRIVATE, maxSize));
    }

    List<Location> locations(String id) {
        return db.query("SELECT storage_id,bucket_name,display_name FROM app_storage WHERE app_id=? ORDER BY sort_order",
                (rs, n) -> new Location(rs.getString(1), rs.getString(2), rs.getString(3)), id);
    }

    void replaceLocations(String id, List<Location> locations) {
        db.update("DELETE FROM app_storage WHERE app_id=?", id);
        int index = 0;
        for (var loc : locations) {
            db.update("INSERT INTO app_storage(app_id,storage_id,bucket_name,display_name,sort_order) VALUES (?,?,?,?,?)",
                    id, loc.storageId(), loc.bucket(), loc.name().strip(), index++);
        }
    }

    Credentials insert(String name, Set<Permission> permissions, List<Location> locations,
                       FileVisibility visibility, long maxSize) {
        String id = SecureRandomUtils.newId();
        String secret = AppSecrets.generate();
        try {
            db.update("""
                    INSERT INTO app (app_id,app_name,secret_ciphertext,permissions,default_visibility,max_size)
                    VALUES (?,?,?,?,?,?)
                    """, id, name, AppSecrets.encrypt(master, id, secret),
                    permissions.stream().map(Enum::name).sorted().collect(Collectors.joining(",")), visibility.name(), maxSize);
            replaceLocations(id, locations);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to protect application credentials", ex);
        }
        return new Credentials(id, secret);
    }

    void invalidate(String id) { cache.remove(id); }

    Credentials rotate(String id) {
        if (Access.current() != Access.ADMIN) throw Access.denied();
        String secret = AppSecrets.generate();
        try {
            if (db.update("UPDATE app SET secret_ciphertext=? WHERE app_id=?",
                    AppSecrets.encrypt(master, id, secret), id) == 0) throw ApiException.missing("App");
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Credential rotation failed", ex);
        }
        invalidate(id);
        return new Credentials(id, secret);
    }

    App requireActive(String id) {
        try { return get(id); }
        catch (ApiException ex) { throw Access.denied(); }
    }

    App get(String id) {
        var cached = cache.get(id);
        long now = System.nanoTime();
        if (cached != null && now - cached.loadedAt() < Duration.ofSeconds(30).toNanos()) return cached;
        var locations = locations(id);
        if (locations.isEmpty()) throw Access.invalid();
        var rows = db.query("SELECT * FROM app WHERE app_id = ?", (rs, n) -> {
            if (!Status.ACTIVE.name().equals(rs.getString("status"))) throw Access.invalid();
            try {
                return new App(id, AppSecrets.decrypt(master, id, rs.getString("secret_ciphertext")),
                        csv(rs.getString("permissions")).stream().map(Permission::valueOf).collect(Collectors.toSet()),
                        locations, FileVisibility.valueOf(rs.getString("default_visibility")),
                        rs.getLong("max_size"), now);
            } catch (GeneralSecurityException | IllegalArgumentException ex) {
                throw new IllegalStateException("Invalid RestFS application configuration", ex);
            }
        }, id);
        if (rows.isEmpty()) throw Access.invalid();
        var app = rows.getFirst();
        cache.put(id, app);
        return app;
    }
}
