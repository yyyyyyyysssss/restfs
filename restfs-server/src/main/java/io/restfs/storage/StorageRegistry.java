package io.restfs.storage;

import io.restfs.api.ApiException;
import io.restfs.auth.AppSecrets;
import io.restfs.support.SecureRandomUtils;
import io.restfs.storage.StorageFactory.Settings;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.security.GeneralSecurityException;
import java.util.*;

@Component
@DependsOnDatabaseInitialization
public final class StorageRegistry {
    public record Input(String storageId, String name, StorageType type, Settings config, Long version) {
        public Input {
            // Names are editable. Persist a separate identity for references, paths and encrypted settings.
            if (storageId == null && (version == null || version == 0))
                storageId = "st_" + SecureRandomUtils.newId();
        }
    }
    record View(String storageId, String name, StorageType type, Settings config, long version,
                boolean enabled, boolean primary) {}
    private record Entry(Input input, ManagedStorage provider) {}
    private record Snapshot(String primary, Map<String,Entry> entries, Map<String,List<String>> buckets) {}
    private volatile Snapshot state;
    private final DirectoryCache directories = new DirectoryCache();
    private final StorageFactory factory;
    private final StorageInstanceMapper instances;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final String master;
    @Value("${restfs.logging.storage.slow-threshold:1s}")
    private java.time.Duration slowThreshold = java.time.Duration.ofSeconds(1);
    private final List<String> initialBuckets;

    StorageRegistry(StorageFactory factory, StorageInstanceMapper instances, TransactionTemplate tx, ObjectMapper json,
                    @Value("${restfs.storage.master-key}") String master, @Value("${file.bucket}") String bucket,
                    @Value("${file.buckets:}") String extra) {
        this.factory = factory;
        this.instances = instances;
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
        if (instances.selectCount(null) == 0) {
            var config = json.convertValue(Map.of("buckets", initialBuckets), Settings.class);
            var local = new Input("LOCAL", "Local", StorageType.LOCAL, config, 1L);
            instances.insert(new StorageInstance("LOCAL", "Local", StorageType.LOCAL, encode(local), true, true, 1L));
        }
        apply(instances.selectList(Wrappers.lambdaQuery(StorageInstance.class)
                .orderByAsc(StorageInstance::getStorageId)));
    }

    private boolean unchanged(StorageInstance row) {
        var cached = state == null ? null : state.entries.get(row.getStorageId());
        return cached != null && cached.input.version.equals(row.getVersion())
                && (cached.provider != null) == row.getEnabled();
    }

    // Share the mutation lock with console edits. Readers continue using the last published snapshot.
    synchronized boolean refresh() {
        if (state == null) return false;
        var previous = state;
        var rows = tx.execute(status -> {
            var versions = instances.versions();
            var changed = versions.stream().filter(row -> !unchanged(row))
                    .map(StorageInstance::getStorageId).toList();
            if (changed.isEmpty()) return versions;
            var details = new HashMap<String, StorageInstance>();
            for (var row : instances.selectByIds(changed)) details.put(row.getStorageId(), row);
            return versions.stream().map(row -> {
                var full = details.get(row.getStorageId());
                if (full == null && unchanged(row)) return row;
                // A writer can commit between the two reads at READ COMMITTED.
                if (full == null || !row.getVersion().equals(full.getVersion())
                        || !row.getEnabled().equals(full.getEnabled()) || !row.getIsDefault().equals(full.getIsDefault()))
                    throw new IllegalStateException("Storage changed during refresh");
                return full;
            }).toList();
        });
        apply(rows);
        return previous != state;
    }

    private void apply(List<StorageInstance> rows) {
        var old = state;
        String primary = null;
        boolean changed = old == null || old.entries.size() != rows.size();
        for (var row : rows) {
            if (!unchanged(row)) changed = true;
            if (row.getIsDefault()) {
                if (primary != null) throw new IllegalStateException("Multiple system defaults");
                primary = row.getStorageId();
            }
        }
        if (!changed && Objects.equals(primary, old.primary)) return;

        var entries = new LinkedHashMap<String, Entry>();
        var created = new ArrayList<ManagedStorage>();
        try {
            for (var row : rows) {
                String id = row.getStorageId();
                var previous = old == null ? null : old.entries.get(id);
                if (unchanged(row)) {
                    entries.put(id, previous);
                    continue;
                }
                var type = row.getStorageType();
                var settings = decode(id, type, row.getConfigCiphertext());
                if (type == StorageType.SMB && settings.signingRequired() == null) settings = settings.withSigning(true);
                var input = new Input(id, row.getName(), type, settings, row.getVersion());
                ManagedStorage client = null;
                if (row.getEnabled()) {
                    if (previous != null && previous.provider != null && previous.input.type == type
                            && previous.input.config.equals(settings)) {
                        client = previous.provider;
                    } else {
                        client = new ManagedStorage(factory.create(id, type, settings), directories, id, slowThreshold);
                        created.add(client);
                    }
                }
                entries.put(id, new Entry(input, client));
            }
            publish(primary, entries);
        } catch (RuntimeException failure) {
            created.forEach(ManagedStorage::close);
            throw failure;
        }
        if (old != null) old.entries.forEach((id, entry) -> {
            var current = entries.get(id);
            if (entry.provider != null && (current == null || current.provider != entry.provider)) entry.provider.close();
        });
    }

    private void publish(String primary, Map<String,Entry> entries) {
        var buckets = new LinkedHashMap<String,List<String>>();
        entries.forEach((id, entry) -> {
            if (entry.provider != null) buckets.put(id, List.copyOf(entry.input.config.buckets()));
        });
        state = new Snapshot(primary != null && buckets.containsKey(primary) ? primary : null, Map.copyOf(entries), Map.copyOf(buckets));
    }

    public String defaultStorageId() { return state.primary; }
    public Set<String> ids() { return state.buckets.keySet(); }

    public Map<String,List<String>> bucketMap() { return state.buckets; }

    public String resolve(String requested) {
        var snapshot = state;
        String id = requested == null ? io.restfs.auth.Access.current().defaultStorage(snapshot.primary) : requested;
        if (id == null) throw ApiException.invalid("No writable default space");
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
        var config = i.config.merge(i.type, old == null ? null : old.input.config);
        if (i.type == StorageType.SMB && config.signingRequired() == null)
            config = config.withSigning(old != null && Boolean.TRUE.equals(old.input.config.signingRequired()));
        return new Input(i.storageId, i.name.strip(), i.type, config, version + 1);
    }

    private void checkRemovedBuckets(Input old, Input next) {
        if (!old.config.sameLocation(old.type, next.config)) {
            if (state.entries.get(old.storageId).provider != null || instances.referencedBucket(old.storageId, null) != null)
                throw ApiException.conflict("New storage location requires a separate instance or an unused, disabled instance");
        }
        var removed = new HashSet<>(old.config.buckets());
        removed.removeIf(key -> next.config.buckets().contains(key)
                && old.config.folder(key).equals(next.config.folder(key)));
        if (removed.isEmpty()) return;
        String used = instances.referencedBucket(old.storageId, removed);
        if (used != null)
            throw ApiException.conflict("Storage space is referenced by files, upload sessions or applications");
    }

    List<String> smbShares(Input input) {
        if (input.type != StorageType.SMB || input.config == null)
            throw ApiException.invalid("SMB settings required");
        // New instances can discover before naming the instance. Edits must pass the normal
        // version and credential-destination checks before reusing a stored password.
        var settings = input.version == null || input.version == 0 ? input.config : prepare(input).config;
        return factory.smbShares(settings);
    }

    S3StorageProvider directTestClient(Input input) {
        var prepared = prepare(input);
        if (prepared.type != StorageType.S3 || prepared.config.downloadMode() != StorageFactory.DownloadMode.REDIRECT)
            throw ApiException.invalid("Select S3 redirect mode first");
        return (S3StorageProvider) factory.create(prepared.storageId, prepared.type, prepared.config);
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
        if (old != null && enabled && !old.input.config.sameLocation(old.input.type, i.config))
            throw ApiException.conflict("Disable the unused instance before changing its location");
        StorageProvider client = factory.create(i.storageId, i.type, i.config);
        try {
            factory.probe(client, i.config);
            String encrypted = encode(i);
            if (encrypted.length() > 60000) throw ApiException.invalid("Storage configuration too large");
            if (old == null) {
                instances.insert(new StorageInstance(i.storageId, i.name, i.type, encrypted, true, false, i.version));
            } else {
                tx.executeWithoutResult(status -> {
                    checkRemovedBuckets(old.input, i);
                    check(instances.configure(i.storageId, input.version, i.name, encrypted));
                });
            }
            replace(i, enabled ? new ManagedStorage(client, directories, i.storageId, slowThreshold) : null);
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
        var entries = new LinkedHashMap<>(state.entries);
        switch (action) {
            case "clear-default" -> {
                if (!id.equals(state.primary)) throw ApiException.conflict("System default changed");
                check(instances.clearDefaultIfCurrent(id, version));
                publish(null, entries);
            }
            case "default" -> {
                require(id);
                tx.executeWithoutResult(status -> {
                    instances.clearDefault();
                    check(instances.setDefault(id, version));
                });
                publish(id, entries);
            }
            case "enable", "disable" -> {
                boolean enable = action.equals("enable");
                if (enable == (entry.provider != null)) return;
                StorageProvider client = enable ? factory.create(id, i.type, i.config) : null;
                try {
                    if (enable) factory.probe(client, i.config);
                    check(instances.setEnabled(id, version, enable));
                    replace(new Input(id, i.name, i.type, i.config, version + 1), enable ? new ManagedStorage(client, directories, i.storageId, slowThreshold) : null);
                    client = null;
                } finally { if (client != null) client.close(); }
            }
            case "delete" -> {
                if (id.equals("LOCAL") || entry.provider != null) throw ApiException.conflict("Disable a non-system instance first");
                if (instances.referencedBucket(id, null) != null)
                    throw ApiException.conflict("Storage is referenced by files, upload sessions or applications");
                check(instances.deleteVersion(id, version));
                entries.remove(id);
                publish(state.primary, entries);
            }
            default -> throw ApiException.invalid("Unknown storage action");
        }
    }

    @PreDestroy
    synchronized void close() {
        var old = state;
        state = null;
        if (old != null) old.entries.values().forEach(e -> { if (e.provider != null) e.provider.close(); });
    }
}
