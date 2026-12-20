package io.restfs.storage;

import io.restfs.api.ApiException;
import io.restfs.auth.AppSecrets;
import io.restfs.storage.StorageFactory.Settings;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.security.GeneralSecurityException;
import java.util.*;

@Component
@DependsOnDatabaseInitialization
public final class StorageRegistry {
    public record Input(String storageId, String name, StorageType type, Settings config, Long version) {}
    record View(String storageId, String name, StorageType type, Settings config, long version,
                boolean enabled, boolean primary) {}
    private record Entry(Input input, ManagedStorage provider) {}
    private record Snapshot(String primary, Map<String,Entry> entries, Map<String,List<String>> buckets) {}
    private volatile Snapshot state;
    private final StorageFactory factory;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final String master;
    private final List<String> initialBuckets;

    StorageRegistry(StorageFactory factory, JdbcTemplate db, TransactionTemplate tx, ObjectMapper json,
                    @Value("${restfs.storage.master-key}") String master, @Value("${file.bucket}") String bucket,
                    @Value("${file.buckets:}") String extra) {
        this.factory = factory;
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.master = master;
        initialBuckets = Arrays.stream((bucket + "," + extra).split(",")).map(String::trim)
                .filter(s -> !s.isBlank()).distinct().toList();
    }

    private String encode(Input i) {
        try {
            return AppSecrets.seal(master, "storage:" + i.storageId + ":" + i.type, json.writeValueAsBytes(i.config));
        } catch (GeneralSecurityException e) { throw new IllegalStateException("Storage encryption failed", e); }
    }

    private Settings decode(String id, StorageType type, String ciphertext) {
        try {
            return json.readValue(AppSecrets.unseal(master, "storage:" + id + ":" + type, ciphertext), Settings.class);
        } catch (GeneralSecurityException e) { throw new IllegalStateException("Check storage master key for " + id, e); }
    }

    @PostConstruct
    void start() {
        if (db.queryForObject("SELECT COUNT(*) FROM storage_instance", Integer.class) == 0) {
            var config = json.convertValue(Map.of("buckets", initialBuckets), Settings.class);
            var local = new Input("LOCAL", "Local", StorageType.LOCAL, config, 1L);
            db.update("INSERT INTO storage_instance(storage_id,name,storage_type,config_ciphertext,enabled,is_default) "
                    + "VALUES ('LOCAL','Local','LOCAL',?,true,true)", encode(local));
        }
        var entries = new LinkedHashMap<String,Entry>();
        var defaults = new ArrayList<String>();
        db.query("SELECT * FROM storage_instance ORDER BY storage_id", rs -> {
            String id = rs.getString("storage_id");
            var type = StorageType.valueOf(rs.getString("storage_type"));
            var settings = decode(id, type, rs.getString("config_ciphertext"));
            var input = new Input(id, rs.getString("name"), type, settings, rs.getLong("version"));
            var client = rs.getBoolean("enabled") ? new ManagedStorage(factory.create(id, type, settings)) : null;
            entries.put(id, new Entry(input, client));
            if (rs.getBoolean("is_default")) defaults.add(id);
        });
        if (defaults.size() != 1 || entries.get(defaults.getFirst()).provider == null)
            throw new IllegalStateException("Exactly one enabled default storage required");
        publish(defaults.getFirst(), entries);
    }

    private void publish(String primary, Map<String,Entry> entries) {
        var buckets = new LinkedHashMap<String,List<String>>();
        entries.forEach((id, entry) -> {
            if (entry.provider != null) buckets.put(id, List.copyOf(entry.input.config.buckets()));
        });
        state = new Snapshot(primary, Map.copyOf(entries), Map.copyOf(buckets));
    }

    public String defaultStorageId() { return state.primary; }
    public Set<String> ids() { return state.buckets.keySet(); }

    public Set<String> visibleIds() {
        var access = io.restfs.auth.Access.current();
        return ids().stream().filter(access::canSeeStorage).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public String visibleDefault() {
        var id = io.restfs.auth.Access.current().defaultStorage(defaultStorageId());
        return visibleIds().contains(id) ? id : null;
    }
    public Map<String,List<String>> bucketMap() { return state.buckets; }

    public String resolve(String requested) {
        var snapshot = state;
        String id = requested == null ? io.restfs.auth.Access.current().defaultStorage(snapshot.primary) : requested;
        if (!snapshot.buckets.containsKey(id)) throw ApiException.invalid("Unknown or disabled storage instance");
        return id;
    }

    public String bucket(String id, String requested) {
        var names = state.buckets.get(id);
        if (names == null || requested != null && !names.contains(requested))
            throw ApiException.invalid("Bucket is not configured for this storage");
        return requested == null ? io.restfs.auth.Access.current().defaultBucket(id, names.getFirst()) : requested;
    }

    public StorageProvider require(String id) {
        Entry entry = state.entries.get(id);
        if (entry == null || entry.provider == null) throw ApiException.conflict("Stored instance is disabled");
        return entry.provider;
    }

    List<View> list() {
        var snapshot = state;
        return snapshot.entries.values().stream().map(e -> {
            var i = e.input;
            return new View(i.storageId, i.name, i.type, i.config.masked(), i.version,
                    e.provider != null, i.storageId.equals(snapshot.primary));
        }).sorted(Comparator.comparing(View::storageId)).toList();
    }

    private Input prepare(Input i) {
        if (i.storageId == null || !i.storageId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
                || StorageFactory.blank(i.name) || i.name.length() > 128 || i.type == null || i.config == null)
            throw ApiException.invalid("Invalid storage ID, name or type");
        Entry old = state.entries.get(i.storageId);
        long version = i.version == null ? 0 : i.version;
        if ((old == null ? 0 : old.input.version) != version || old != null && old.input.type != i.type)
            throw ApiException.conflict("Instance exists or has changed. Refresh and retry");
        if (old == null && state.entries.keySet().stream().anyMatch(i.storageId::equalsIgnoreCase))
            throw ApiException.conflict("Storage ID already exists");
        return new Input(i.storageId, i.name.strip(), i.type, i.config.merge(old == null ? null : old.input.config),
                version + 1);
    }

    void test(Input input) {
        var i = prepare(input);
        try (var client = factory.create(i.storageId, i.type, i.config)) {
            factory.probe(client, i.config);
        }
    }

    synchronized void save(Input input) {
        var i = prepare(input);
        Entry old = state.entries.get(i.storageId);
        boolean enabled = old == null || old.provider != null;
        StorageProvider client = factory.create(i.storageId, i.type, i.config);
        try {
            factory.probe(client, i.config);
            String encrypted = encode(i);
            if (encrypted.length() > 60000) throw ApiException.invalid("Storage configuration too large");
            if (old == null) {
                db.update("INSERT INTO storage_instance(storage_id,name,storage_type,config_ciphertext,enabled,is_default) "
                        + "VALUES (?,?,?,?,true,false)", i.storageId, i.name, i.type.name(), encrypted);
            } else {
                check(db.update("UPDATE storage_instance SET name=?,config_ciphertext=?,version=version+1 "
                        + "WHERE storage_id=? AND version=?", i.name, encrypted, i.storageId, input.version));
            }
            replace(i, enabled ? new ManagedStorage(client) : null);
            if (enabled) client = null;
        } finally { if (client != null) client.close(); }
    }

    private void replace(Input i, ManagedStorage client) {
        var entries = new LinkedHashMap<>(state.entries);
        Entry old = entries.put(i.storageId, new Entry(i, client));
        publish(state.primary, entries);
        if (old != null && old.provider != null) old.provider.close();
    }

    private static void check(int affected) {
        if (affected != 1) throw ApiException.conflict("Storage changed, refresh and retry");
    }

    synchronized void change(String id, long version, String action) {
        Entry entry = state.entries.get(id);
        if (entry == null) throw ApiException.missing("Storage");
        var i = entry.input;
        if (version != i.version) throw ApiException.conflict("Storage changed, refresh and retry");
        if (state.primary.equals(id)) throw ApiException.conflict("Choose another default storage first");
        var entries = new LinkedHashMap<>(state.entries);
        switch (action) {
            case "default" -> {
                require(id);
                tx.executeWithoutResult(status -> {
                    db.update("UPDATE storage_instance SET is_default=false WHERE is_default=true");
                    check(db.update("UPDATE storage_instance SET is_default=true WHERE storage_id=? AND enabled=true AND version=?", id, version));
                });
                publish(id, entries);
            }
            case "enable", "disable" -> {
                boolean enable = action.equals("enable");
                if (enable == (entry.provider != null)) return;
                StorageProvider client = enable ? factory.create(id, i.type, i.config) : null;
                try {
                    if (enable) factory.probe(client, i.config);
                    check(db.update("UPDATE storage_instance SET enabled=?,version=version+1 WHERE storage_id=? AND version=?",
                            enable, id, version));
                    replace(new Input(id, i.name, i.type, i.config, version + 1), enable ? new ManagedStorage(client) : null);
                    client = null;
                } finally { if (client != null) client.close(); }
            }
            case "delete" -> {
                if (id.equals("LOCAL") || entry.provider != null) throw ApiException.conflict("Disable a non-system instance first");
                if (db.queryForObject("SELECT COUNT(*) FROM file_object WHERE storage_id=?", Long.class, id) > 0
                        || db.queryForObject("SELECT COUNT(*) FROM upload_session WHERE storage_id=?", Long.class, id) > 0
                        || db.queryForObject("SELECT COUNT(*) FROM app_storage WHERE storage_id=?", Long.class, id) > 0)
                    throw ApiException.conflict("Storage is referenced by files, upload sessions or applications");
                check(db.update("DELETE FROM storage_instance WHERE storage_id=? AND version=?", id, version));
                entries.remove(id);
                publish(state.primary, entries);
            }
            default -> throw ApiException.invalid("Unknown storage action");
        }
    }

    @PreDestroy
    void close() {
        if (state != null) state.entries.values().forEach(e -> { if (e.provider != null) e.provider.close(); });
    }
}
