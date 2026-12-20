package io.restfs.storage;

import io.restfs.api.ApiException;
import java.util.*;

public interface StorageBrowser {
    record Destination(String bucket, String folder, String name, boolean parents, boolean replace) {
        public Destination(String bucket, String folder, String name) { this(bucket, folder, name, false, false); }
        public Destination {
            ObjectKey.validateBucket(bucket);
            if (folder == null || !valid(name) || ObjectKey.thumbnail(name))
                throw ApiException.invalid("Invalid or reserved filename");
            validate(folder.isEmpty() ? name : folder + "/" + name);
        }

        public String path() { return folder.isEmpty() ? name : folder + "/" + name; }
    }

    enum Action { MKDIR, RENAME, RMDIR }
    record Change(Action action, String bucket, String path, String name, boolean directory, String newName) {
        public Change {
            if (action == null || bucket == null || !valid(name) || path == null || ObjectKey.thumbnail(name))
                throw ApiException.invalid("Invalid name");
            validate(path.isEmpty() ? name : path + "/" + name);
            if (action != Action.RENAME && !directory) throw ApiException.invalid("Folder required");
            if (action == Action.RENAME) {
                if (!valid(newName) || ObjectKey.thumbnail(newName)) throw ApiException.invalid("Invalid name");
                validate(path.isEmpty() ? newName : path + "/" + newName);
            }
        }
        public String source() { return path.isEmpty() ? name : path + "/" + name; }
        public String target() { return path.isEmpty() ? newName : path + "/" + newName; }
    }

    void change(Change change);

    record Item(String name, boolean directory, long size, Long modifiedAt) {
        public Item(String name, boolean directory, long size) { this(name, directory, size, null); }
    }
    record Page(List<Item> items, String next) {}

    Page browse(String bucket, String path, String cursor);

    static boolean valid(String name) {
        return name != null && !name.isBlank() && !name.equals(".") && !name.equals("..")
                && !name.matches(".*[/:\\\\%\\p{Cntrl}].*") && !name.endsWith(".") && !name.endsWith(" ")
                && name.chars().noneMatch(Character::isISOControl)
                && !name.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")
                && !name.endsWith(".parts") && !name.endsWith(".upload") && !name.endsWith(".tmp");
    }

    static void validate(String path) {
        if (path == null || path.isEmpty() || path.length() > 1024 ||
                !Arrays.stream(path.split("/", -1)).allMatch(StorageBrowser::valid))
            throw ApiException.invalid("Invalid storage path");
    }

    static Page page(Iterable<Item> items, String cursor) {
        var sorted = new TreeMap<String,Item>();
        for (Item item : items) {
            if (!valid(item.name) || cursor != null && item.name.compareTo(cursor) <= 0) continue;
            sorted.put(item.name, item);
            if (sorted.size() > 101) sorted.pollLastEntry();
        }
        boolean more = sorted.size() > 100;
        if (more) sorted.pollLastEntry();
        return new Page(List.copyOf(sorted.values()), more ? sorted.lastKey() : null);
    }
}
