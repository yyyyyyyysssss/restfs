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
    enum WebdavMode { OFF, READ_ONLY, READ_WRITE }
    enum WebdavAuth { INDEPENDENT, APP_SECRET }
    enum Permission { UPLOAD, GRANT, READ, CHECK, DELETE, SIGN, PUBLIC, MONITOR }

    record Location(@NotBlank String storageId, @NotBlank String bucket,
                    @NotBlank @jakarta.validation.constraints.Pattern(regexp="[a-z][a-z0-9_-]{0,63}") String space) {}
    record Principal(String id, byte[] secret, Set<Permission> permissions, List<Location> locations,
               FileVisibility visibility, long maxSize, WebdavMode webdavMode, byte[] davHash, long loadedAt) {
        Optional<Location> writable(String space) {
            return locations.stream()
                    .filter(l -> l.space().equals(Objects.requireNonNullElse(space, "default"))).findFirst();
        }

        boolean allows(String storage, String bucket) {
            return locations.stream().anyMatch(l -> l.storageId().equals(storage) && l.bucket().equals(bucket));
        }
    }

    private final AppMapper records;
    private final AppSpaceMapper bindings;
    private final byte[] master;
    private final long cacheTtlNanos;
    private final Map<String, Principal> cache = Collections.synchronizedMap(new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Principal> entry) {
            return size() > 1024;
        }
    });

    AppRegistry(AppMapper records, AppSpaceMapper bindings, @Value("${restfs.auth.master-key}") String master,
                @Value("${restfs.auth.app-cache-ttl:30s}") Duration cacheTtl) {
        if (cacheTtl.isNegative()) throw new IllegalArgumentException("Negative application cache TTL");
        this.cacheTtlNanos = cacheTtl.toNanos();
        this.records = records;
        this.bindings = bindings;
        this.master = AppSecrets.key(master);
    }

    private static Set<String> csv(String value) {
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record Credentials(String appId, String appSecret, String webdavPassword) {
        @Override public String toString() { return "Credentials[appId=" + appId + "]"; }
    }

    @org.springframework.beans.factory.annotation.Autowired
    void initialize(StorageRegistry storage, TransactionTemplate tx,
                    @Value("${restfs.upload.max-size:10737418240}") long maxSize) {
        if (records.selectCount(null) != 0) return;
        String id = storage.defaultStorageId();
        if (id == null) return;
        String bucket = storage.bucket(id, null);
        tx.executeWithoutResult(status -> insert("个人空间",
                Set.of(Permission.UPLOAD, Permission.READ, Permission.GRANT, Permission.SIGN, Permission.CHECK),
                List.of(new Location(id, bucket, "default")), FileVisibility.PRIVATE, maxSize, WebdavMode.OFF,
                WebdavAuth.INDEPENDENT));
    }

    List<Location> locations(String id) {
        return bindings.locations(id).stream().map(AppSpace::location).toList();
    }

    void replaceLocations(String id, List<Location> locations) {
        bindings.deleteForApp(id);
        for (var loc : locations)
            bindings.insert(new AppSpace(id, loc.storageId(), loc.bucket(), loc.space()));
    }

    Credentials insert(String name, Set<Permission> permissions, List<Location> locations,
                       FileVisibility visibility, long maxSize, WebdavMode webdavMode, WebdavAuth auth) {
        String id = SecureRandomUtils.newId();
        String secret = AppSecrets.generate();
        try {
            records.insert(new App(id, name, AppSecrets.encrypt(master, id, secret),
                    permissions.stream().map(Enum::name).sorted().collect(Collectors.joining(",")),
                    visibility, maxSize, Status.ACTIVE, webdavMode));
            replaceLocations(id, locations);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to protect application credentials", ex);
        }
        String password = configureDav(id, webdavMode, auth);
        return new Credentials(id, secret, password);
    }

    // Only server-generated random passwords are accepted. Bind each verifier to its application.
    static byte[] davHash(String id, String password) {
        return org.apache.commons.codec.digest.DigestUtils.sha256("restfs:dav:" + id + ":" + password);
    }

    /** Run in the same transaction as the application insert/update. */
    String configureDav(String id, WebdavMode mode, WebdavAuth requested) {
        String previous = records.davHash(id);
        if (requested == WebdavAuth.APP_SECRET) {
            if (previous != null) records.removeDavPassword(id);
            return null;
        }
        if (previous == null && requested == null || previous != null && !previous.isEmpty()) return null;
        if (mode == null) mode = records.selectById(id).getWebdavMode();
        String password = mode == WebdavMode.OFF ? null : AppSecrets.generateDavPassword();
        String hash = password == null ? null : HexFormat.of().formatHex(davHash(id, password));
        if (previous == null) records.insertDavPassword(id, hash);
        else if (password != null) records.replaceDavPassword(id, hash);
        return password;
    }

    Credentials rotateDav(String id) {
        if (Access.current() != Access.ADMIN) throw Access.denied();
        String password = AppSecrets.generateDavPassword();
        if (records.replaceDavPassword(id, HexFormat.of().formatHex(davHash(id, password))) != 1)
            throw ApiException.conflict("Independent WebDAV password is not enabled");
        invalidate(id);
        return new Credentials(id, null, password);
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
        return new Credentials(id, secret, null);
    }

    Principal requireActive(String id) {
        try { return get(id); }
        catch (ApiException ex) { throw Access.denied(); }
    }

    Principal get(String id) {
        var cached = cache.get(id);
        long now = System.nanoTime();
        if (cached != null && now - cached.loadedAt() < cacheTtlNanos) return cached;
        var locations = locations(id);

        var row = records.selectById(id);
        if (row == null || row.getStatus() != Status.ACTIVE) throw Access.invalid();
        Principal app;
        try {
            String hash = records.davHash(id);
            app = new Principal(id, AppSecrets.decrypt(master, id, row.getSecretCiphertext()),
                    csv(row.getPermissions()).stream().map(Permission::valueOf).collect(Collectors.toSet()),
                    locations, row.getDefaultVisibility(), row.getMaxSize(), row.getWebdavMode(),
                    hash == null ? null : HexFormat.of().parseHex(hash), now);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid RestFS application configuration", ex);
        }
        if (cacheTtlNanos > 0) cache.put(id, app);
        return app;
    }
}
