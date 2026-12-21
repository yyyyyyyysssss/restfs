package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.file.FileVisibility;
import io.restfs.storage.StorageRegistry;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.transaction.support.TransactionTemplate;
import io.restfs.support.SecureRandomUtils;
import org.springframework.beans.factory.annotation.Value;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
    record Principal(String id, byte[] secret, Set<Permission> permissions, List<Location> locations,
               FileVisibility visibility, long maxSize, long loadedAt) {
        boolean allows(String storage, String bucket) {
            return locations.stream().anyMatch(l -> l.storageId().equals(storage) && l.bucket().equals(bucket));
        }
    }

    private final AppMapper records;
    private final AppStorageMapper bindings;
    private final byte[] master;
    private final Map<String, Principal> cache = Collections.synchronizedMap(new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Principal> entry) {
            return size() > 1024;
        }
    });

    AppRegistry(AppMapper records, AppStorageMapper bindings, @Value("${restfs.auth.master-key}") String master) {
        this.records = records;
        this.bindings = bindings;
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
        if (records.selectCount(null) != 0) return;
        String id = storage.defaultStorageId();
        String bucket = storage.bucket(id, null);
        tx.executeWithoutResult(status -> insert("个人空间",
                Set.of(Permission.UPLOAD, Permission.READ, Permission.GRANT, Permission.SIGN, Permission.CHECK),
                List.of(new Location(id, bucket, id + " / " + bucket)), FileVisibility.PRIVATE, maxSize));
    }

    List<Location> locations(String id) {
        return bindings.locations(id).stream().map(AppStorage::location).toList();
    }

    void replaceLocations(String id, List<Location> locations) {
        bindings.deleteForApp(id);
        int index = 0;
        for (var loc : locations)
            bindings.insert(new AppStorage(id, loc.storageId(), loc.bucket(), loc.name().strip(), index++));
    }

    Credentials insert(String name, Set<Permission> permissions, List<Location> locations,
                       FileVisibility visibility, long maxSize) {
        String id = SecureRandomUtils.newId();
        String secret = AppSecrets.generate();
        try {
            records.insert(new App(id, name, AppSecrets.encrypt(master, id, secret),
                    permissions.stream().map(Enum::name).sorted().collect(Collectors.joining(",")),
                    visibility, maxSize, Status.ACTIVE));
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
            if (records.update(Wrappers.lambdaUpdate(App.class)
                    .eq(App::getAppId, id)
                    .set(App::getSecretCiphertext, AppSecrets.encrypt(master, id, secret))) == 0) throw ApiException.missing("App");
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Credential rotation failed", ex);
        }
        invalidate(id);
        return new Credentials(id, secret);
    }

    Principal requireActive(String id) {
        try { return get(id); }
        catch (ApiException ex) { throw Access.denied(); }
    }

    Principal get(String id) {
        var cached = cache.get(id);
        long now = System.nanoTime();
        if (cached != null && now - cached.loadedAt() < Duration.ofSeconds(30).toNanos()) return cached;
        var locations = locations(id);
        if (locations.isEmpty()) throw Access.invalid();
        var row = records.selectById(id);
        if (row == null || row.getStatus() != Status.ACTIVE) throw Access.invalid();
        Principal app;
        try {
            app = new Principal(id, AppSecrets.decrypt(master, id, row.getSecretCiphertext()),
                    csv(row.getPermissions()).stream().map(Permission::valueOf).collect(Collectors.toSet()),
                    locations, row.getDefaultVisibility(), row.getMaxSize(), now);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid RestFS application configuration", ex);
        }
        cache.put(id, app);
        return app;
    }
}
