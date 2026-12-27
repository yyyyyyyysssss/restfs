package io.restfs.storage;

import io.restfs.support.SecureRandomUtils;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** A bucket and its object name always travel together, including during recovery. */
public record ObjectKey(String bucket, String key, String externalPath, String appId) {
    public ObjectKey(String bucket, String key, String externalPath) { this(bucket, key, externalPath, null); }

    public ObjectKey sibling(String name) { return new ObjectKey(bucket, name, null, appId); }

    String localPath() {
        String name = safeFilename();
        String prefix = appId == null ? "" : "app-" + appId + "/";
        return prefix + name.substring(0, 2) + "/" + name.substring(2, 4) + "/" + name;
    }

    String managedPath() {
        return appId == null ? localPath() : ".restfs/" + localPath();
    }

    public ObjectKey(String bucket, String key) { this(bucket, key, null); }

    String readKey() { return externalPath != null ? externalPath : appId == null ? key : managedPath(); }
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    public ObjectKey {
        validateBucket(bucket);
        if (appId != null && !appId.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid app namespace");
        if (externalPath != null) StorageBrowser.validate(externalPath);
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Empty object key");
    }

    private static final String STEM = "[a-f0-9]{32}(?:\\.(?:[a-zA-Z0-9]{1,16}|(?i:tar\\.(?:gz|bz2|xz|zst))))?";
    private static final Pattern ORIGINAL = Pattern.compile(STEM);
    private static final Pattern VARIANT = Pattern.compile(STEM + "\\.thumb-[0-9]{1,4}\\.(?:jpg|png|gif|bmp|tiff|wbmp)");
    private static final Pattern SUFFIX = Pattern.compile("(?i)\\.(tar\\.(?:gz|bz2|xz|zst)|[a-z0-9]{1,16})$");

    public static boolean managed(String name) { return ORIGINAL.matcher(name).matches(); }

    public static String generate(String filename, String type) {
        var match = SUFFIX.matcher(filename);
        String suffix = match.find() && match.start() > 0 ? match.group() : "";
        if (suffix.isEmpty()) {
            suffix = switch (type.split(";", 2)[0].strip().toLowerCase(Locale.ROOT)) {
                case "image/jpeg" -> ".jpg";
                case "image/png" -> ".png";
                case "image/gif" -> ".gif";
                case "image/webp" -> ".webp";
                case "image/avif" -> ".avif";
                case "image/heic" -> ".heic";
                case "video/mp4" -> ".mp4";
                case "video/webm" -> ".webm";
                case "video/quicktime" -> ".mov";
                case "video/x-matroska" -> ".mkv";
                case "audio/mpeg" -> ".mp3";
                case "audio/mp4" -> ".m4a";
                case "audio/flac" -> ".flac";
                case "audio/wav" -> ".wav";
                case "application/pdf" -> ".pdf";
                case "application/zip" -> ".zip";
                case "text/plain" -> ".txt";
                default -> "";
            };
        }
        if (Set.of(".parts", ".upload", ".tmp").contains(suffix.toLowerCase(Locale.ROOT))) suffix = "";
        return SecureRandomUtils.newObjectKey() + suffix;
    }

    String safeFilename() {
        if (!managed(key) && !VARIANT.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid object key");
        }
        return key;
    }

    static void validateBucket(String bucket) {
        if (bucket == null || !BUCKET.matcher(bucket).matches() || bucket.contains("..")
                || bucket.matches("[0-9]+(\\.[0-9]+){3}")
                || bucket.matches("(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")) {
            throw new IllegalArgumentException("Invalid bucket name: " + bucket);
        }
    }
}
