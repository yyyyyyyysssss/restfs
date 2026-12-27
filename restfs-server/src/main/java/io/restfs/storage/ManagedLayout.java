package io.restfs.storage;

/** Physical layout of managed objects. Each level consumes two hex digits of the object ID. */
public record ManagedLayout(int shardDepth) {
    public static final ManagedLayout FLAT = new ManagedLayout(0);
    public static final ManagedLayout DEFAULT = new ManagedLayout(1);

    public ManagedLayout {
        if (shardDepth < 0 || shardDepth > 16) {
            throw new IllegalArgumentException("Shard depth must fit the 32-digit object ID");
        }
    }

    public String path(ObjectKey object) {
        String name = object.safeFilename();
        var path = new StringBuilder();
        if (object.appId() != null) path.append("app-").append(object.appId()).append('/');
        for (int i = 0; i < shardDepth * 2; i += 2) {
            path.append(name, i, i + 2).append('/');
        }
        return path.append(name).toString();
    }
}
