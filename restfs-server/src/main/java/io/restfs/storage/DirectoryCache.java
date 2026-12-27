package io.restfs.storage;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.restfs.storage.StorageBrowser.Item;
import io.restfs.storage.StorageBrowser.Page;

import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/** Each managed storage instance owns a unique namespace, including after reconfiguration. */
final class DirectoryCache {
    private record Key(Object owner, String bucket, String path) {}
    private final Cache<Key, Listing> cache;
    private final int maxDirectoryBytes;

    DirectoryCache() { this(64 << 20, 16 << 20); }

    DirectoryCache(int totalBytes, int maxDirectoryBytes) {
        this.maxDirectoryBytes = Math.min(totalBytes, maxDirectoryBytes);
        cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(60))
                .maximumWeight(totalBytes)
                .weigher((Key key, Listing listing) -> listing.weight + 256
                        + 2 * (key.bucket.length() + key.path.length() + (listing.cursor == null ? 0 : listing.cursor.length())))
                .build();
    }

    Page browse(Object owner, StorageBrowser provider, String bucket, String path, String cursor, int limit, boolean refresh) {
        var key = new Key(owner, bucket, path);
        if (refresh) cache.invalidate(key);
        var candidate = new Listing(cursor, limit, maxDirectoryBytes);
        var listing = cache.get(key, ignored -> {
            provider.scan(bucket, path, candidate);
            // Returning null leaves oversized scans out of the cache.
            return candidate.overflow ? null : candidate;
        });
        return (listing == null ? candidate : listing).page(cursor, limit);
    }

    static Page uncached(StorageBrowser provider, String bucket, String path, String cursor, int limit) {
        var listing = new Listing(cursor, limit, 0);
        provider.scan(bucket, path, listing);
        return listing.page(cursor, limit);
    }

    void invalidate(Object owner, String bucket, String folder, boolean parents) {
        cache.invalidate(new Key(owner, bucket, folder));
        while (parents && !folder.isEmpty()) {
            folder = folder.substring(0, Math.max(0, folder.lastIndexOf('/')));
            cache.invalidate(new Key(owner, bucket, folder));
        }
    }

    void subtree(Object owner, String bucket, String path) {
        cache.asMap().keySet().removeIf(k -> k.owner == owner && k.bucket.equals(bucket)
                && (k.path.equals(path) || k.path.startsWith(path + "/")));
    }

    void retire(Object owner) {
        cache.asMap().keySet().removeIf(k -> k.owner == owner);
    }

    // Capture the whole sorted directory when it fits. Otherwise keep just the
    // requested page and one lookahead entry, without restarting the remote scan.
    interface Restartable extends Consumer<Item> {
        void reset();
    }

    private static final class Listing implements Restartable {
        final NavigableMap<String, Item> items = new TreeMap<>();
        final String cursor;
        final int limit, budget;
        int weight;
        boolean overflow;

        Listing(String cursor, int limit, int budget) {
            this.cursor = cursor;
            this.limit = limit;
            this.budget = budget;
        }

        @Override public void reset() {
            items.clear();
            weight = 0;
            overflow = false;
        }

        @Override public void accept(Item item) {
            String name = item.name();
            if (!StorageBrowser.valid(name)) return;
            if (overflow && cursor != null && name.compareTo(cursor) <= 0) return;
            if (items.put(name, item) == null && !overflow) {
                weight += 192 + 2 * name.length();
                if (weight > budget) {
                    overflow = true;
                    if (cursor != null) items.headMap(cursor, true).clear();
                }
            }
            if (overflow) while (items.size() > limit + 1) items.pollLastEntry();
        }

        Page page(String after, int size) {
            var rest = after == null ? items : items.tailMap(after, false);
            var iterator = rest.values().iterator();
            var result = new ArrayList<Item>(size);
            while (iterator.hasNext() && result.size() < size) result.add(iterator.next());
            return new Page(List.copyOf(result), iterator.hasNext() ? result.getLast().name() : null);
        }
    }
}
