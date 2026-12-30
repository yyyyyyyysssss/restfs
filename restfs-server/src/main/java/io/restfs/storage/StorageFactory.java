package io.restfs.storage;

import io.restfs.api.ApiException;
import io.restfs.config.S3Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.*;
import java.nio.file.*;
import java.util.*;

@Component
final class StorageFactory {
    private static final InetAddress AWS_IPV6_IMDS = address(
            0xfd, 0, 0x0e, 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54);
    private final Path base;
    private final List<String> allowedHosts;

    private static InetAddress address(int... raw) {
        byte[] bytes = new byte[raw.length];
        for (int i = 0; i < raw.length; i++) bytes[i] = (byte) raw[i];
        try { return InetAddress.getByAddress(bytes); }
        catch (UnknownHostException impossible) { throw new IllegalStateException(impossible); }
    }

    @Value("${restfs.upload.staging-directory:}")
    private String stagingDirectory = "";

    private Path staging(StorageType type, String id) {
        // Keep the default WebDAV layout so in-progress uploads survive an upgrade.
        Path parent = stagingDirectory.isBlank()
                ? base.resolve(type == StorageType.WEBDAV ? ".dav" : ".staging")
                : Path.of(stagingDirectory).toAbsolutePath().normalize().resolve(type.name());
        Path dir = parent.resolve(id);
        if (Files.isSymbolicLink(parent) || Files.isSymbolicLink(dir))
            throw ApiException.invalid("Invalid staging path");
        return dir;
    }

    StorageFactory(@Value("${file.root}") String root, @Value("${restfs.storage.allowed-hosts:}") String hosts) {
        base = Path.of(root).toAbsolutePath().normalize();
        allowedHosts = Arrays.stream(hosts.split(",")).map(StorageFactory::normalizeHost)
                .filter(s -> !s.isEmpty()).toList();
    }

    enum DownloadMode { PROXY, REDIRECT }

    record Settings(List<String> buckets, String endpoint, String region, Boolean pathStyle,
                    Boolean useProxy, String accessKey, String secretKey, String sessionToken,
                    String host, Integer port, String username, String password, String fingerprint, String root,
                    Map<String, String> folders, String share, String domain, DownloadMode downloadMode,
                    String publicEndpoint, Integer presignExpireSeconds, Integer previewCacheSeconds,
                    Boolean signingRequired) {
        Settings {
            if (blank(share)) share = null;
            folders = folders == null ? Map.of() : Map.copyOf(folders);
            downloadMode = Objects.requireNonNullElse(downloadMode, DownloadMode.PROXY);
        }

        String folder(String bucket) { return folders.getOrDefault(bucket, bucket); }

        boolean sameLocation(StorageType type, Settings other) {
            return switch (type) {
                case LOCAL -> true;
                case S3 -> Objects.equals(endpoint, other.endpoint)
                        && Boolean.TRUE.equals(pathStyle) == Boolean.TRUE.equals(other.pathStyle)
                        && Objects.equals(blank(region) ? "us-east-1" : region,
                                blank(other.region) ? "us-east-1" : other.region);
                case WEBDAV -> Objects.equals(endpoint, other.endpoint) && Objects.equals(username, other.username);
                case SMB, SFTP -> {
                    int defaultPort = type == StorageType.SMB ? 445 : 22;
                    yield Objects.equals(normalizeHost(host), normalizeHost(other.host))
                            && Objects.requireNonNullElse(port, defaultPort).equals(Objects.requireNonNullElse(other.port, defaultPort))
                            && Objects.equals(root, other.root)
                            // A NAS can map the same share name to a per-user home directory.
                            && Objects.equals(username, other.username)
                            && (type != StorageType.SMB || Objects.equals(share, other.share)
                                && Objects.equals(Objects.toString(domain, ""), Objects.toString(other.domain, "")));
                }
            };
        }

        void validateFolders(String id, StorageType type) {
            if (folders.isEmpty()) return;
            if (type == StorageType.S3 || !buckets.containsAll(folders.keySet()))
                throw ApiException.invalid("Invalid storage folder mapping");
            var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (String bucket : buckets) {
                String name = folder(bucket);
                if (name.isEmpty()) {
                    // The built-in local root also holds other instances and staging data.
                    if (buckets.size() != 1 || type == StorageType.LOCAL && id.equals("LOCAL"))
                        throw ApiException.invalid("Root must be an isolated storage space");
                } else if (name.length() > 255 || name.startsWith(".") || !StorageBrowser.valid(name)
                        || name.matches(".*[<>\"|?*].*") || !names.add(name)) {
                    throw ApiException.invalid("Invalid or duplicate directory name");
                }
            }
        }

        @Override public String toString() { return "Storage settings [redacted]"; }

        Settings withSigning(boolean required) {
            return new Settings(buckets, endpoint, region, pathStyle, useProxy, accessKey, secretKey, sessionToken,
                    host, port, username, password, fingerprint, root, folders,
                    share, domain, downloadMode, publicEndpoint, presignExpireSeconds, previewCacheSeconds, required);
        }

        Settings masked() {
            return new Settings(buckets, endpoint, region, pathStyle, useProxy, null, null, null,
                    host, port, username, null, fingerprint, root, folders,
                    share, domain, downloadMode, publicEndpoint, presignExpireSeconds, previewCacheSeconds, signingRequired);
        }

        Settings merge(StorageType type, Settings previous) {
            if (previous == null) return this;
            // A connection test must never forward saved credentials to a new destination.
            boolean changed = switch (type) {
                case S3 -> !Objects.equals(endpoint, previous.endpoint);
                case WEBDAV -> !Objects.equals(endpoint, previous.endpoint) || !Objects.equals(username, previous.username);
                case SMB -> !Objects.equals(normalizeHost(host), normalizeHost(previous.host)) || !Objects.equals(port, previous.port)
                        || !Objects.equals(domain, previous.domain) || !Objects.equals(username, previous.username);
                case SFTP -> !Objects.equals(normalizeHost(host), normalizeHost(previous.host)) || !Objects.equals(port, previous.port)
                        || !Objects.equals(fingerprint, previous.fingerprint) || !Objects.equals(username, previous.username);
                case LOCAL -> false;
            };
            if (changed) return this;
            return new Settings(buckets, endpoint, region, pathStyle, useProxy,
                    blank(accessKey) ? previous.accessKey : accessKey, blank(secretKey) ? previous.secretKey : secretKey,
                    blank(sessionToken) ? previous.sessionToken : sessionToken, host, port, username,
                    blank(password) ? previous.password : password, fingerprint, root, folders,
                    share, domain, downloadMode, publicEndpoint, presignExpireSeconds, previewCacheSeconds, signingRequired);
        }
    }

    static boolean blank(String s) { return s == null || s.isBlank(); }

    static String normalizeHost(String host) {
        if (host == null) return "";
        String trimmed = host.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            String inner = trimmed.substring(1, trimmed.length() - 1);
            if (inner.indexOf(':') >= 0) return inner;
        }
        return trimmed;
    }

    private static boolean restrictedAddress(InetAddress ip, boolean listed) {
        if (ip.isAnyLocalAddress() || ip.isMulticastAddress() || ip.isLinkLocalAddress()
                || (!listed && ip.isLoopbackAddress())) return true;
        byte[] bytes = ip.getAddress();
        if (bytes.length == 4 && bytes[0] == 0) return true;
        return ip.getHostAddress().equals("100.100.100.200") || ip.equals(AWS_IPV6_IMDS);
    }

    private String checkHost(String host) {
        String normalized = normalizeHost(host);
        if (blank(normalized) || !normalized.matches("[a-zA-Z0-9.:_-]+")) throw ApiException.invalid("Invalid host");
        boolean listed = allowedHosts.stream().anyMatch(normalized::equalsIgnoreCase);
        if (!allowedHosts.isEmpty() && !listed) throw ApiException.invalid("Host is outside the storage allowlist");
        try {
            for (var ip : InetAddress.getAllByName(normalized)) {
                if (restrictedAddress(ip, listed))
                    throw ApiException.invalid("Storage host is restricted");
            }
        } catch (UnknownHostException e) {
            throw ApiException.invalid("Cannot resolve storage host");
        }
        return normalized;
    }

    private URI endpoint(String value) {
        if (blank(value)) throw ApiException.invalid("Endpoint required");
        URI uri = URI.create(value);
        if (!Set.of("https", "http").contains(Objects.toString(uri.getScheme(), ""))
                || uri.getRawUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535)
            throw ApiException.invalid("Use an HTTP(S) endpoint without credentials or query parameters");
        checkHost(uri.getHost());
        return uri;
    }

    private int smbPort(Settings s) {
        checkHost(s.host);
        int port = Objects.requireNonNullElse(s.port, 445);
        if (port < 1 || port > 65535 || blank(s.username) || blank(s.password))
            throw ApiException.invalid("SMB host, port and credentials required");
        return port;
    }

    List<String> smbShares(Settings s) {
        return SmbShares.discover(s, smbPort(s));
    }

    StorageProvider create(String id, StorageType type, Settings s) {
        try {
            if (s == null || s.buckets == null || s.buckets.isEmpty() || s.buckets.size() > 32)
                throw ApiException.invalid("Specify 1 to 32 buckets");
            s.buckets.forEach(ObjectKey::validateBucket);
            s.validateFolders(id, type);
            if (new HashSet<>(s.buckets).size() != s.buckets.size())
                throw ApiException.invalid("Duplicate bucket");
            if (type == StorageType.S3 || type == StorageType.WEBDAV) endpoint(s.endpoint);
            return switch (type) {
                case LOCAL -> {
                    Path dir = id.equals("LOCAL") ? base : base.resolve(".instances").resolve(id);
                    if (Files.isSymbolicLink(dir) || Files.isSymbolicLink(base.resolve(".instances")))
                        throw ApiException.invalid("Invalid local storage path");
                    yield new LocalStorageProvider(dir.toString(), s.folders);
                }
                case S3 -> {
                    if (blank(s.accessKey) || blank(s.secretKey)) throw ApiException.invalid("S3 credentials required");
                    var config = new S3Config();
                    config.setEndpoint(s.endpoint);
                    config.setRegion(blank(s.region) ? "us-east-1" : s.region);
                    config.setAccessKey(s.accessKey);
                    config.setSecretKey(s.secretKey);
                    config.setSessionToken(Objects.toString(s.sessionToken, ""));
                    config.setPathStyle(Boolean.TRUE.equals(s.pathStyle));
                    config.setUseProxy(Boolean.TRUE.equals(s.useProxy));
                    if (s.downloadMode != DownloadMode.REDIRECT) yield new S3StorageProvider(config.s3Client());
                    int ttl = Objects.requireNonNullElse(s.presignExpireSeconds, 900);
                    if (ttl < 1 || ttl > 604800) throw ApiException.invalid("Invalid presign lifetime");
                    int cache = Objects.requireNonNullElse(s.previewCacheSeconds, 0);
                    if (cache < 0 || cache > 604800) throw ApiException.invalid("Invalid preview cache lifetime");
                    URI target = endpoint(blank(s.publicEndpoint) ? s.endpoint : s.publicEndpoint);
                    var client = config.s3Client();
                    try {
                        yield new S3StorageProvider(client, config.presigner(target), ttl, cache);
                    } catch (RuntimeException failure) {
                        client.close();
                        throw failure;
                    }
                }
                case SMB -> new SmbStorageProvider(normalizeHost(s.host), smbPort(s), s.share, s.domain, s.username, s.password,
                        s.root, s.folders, Boolean.TRUE.equals(s.signingRequired), s.buckets);
                case SFTP -> {
                    String host = checkHost(s.host);
                    if (blank(s.username) || blank(s.password) || blank(s.root) || blank(s.fingerprint))
                        throw ApiException.invalid("SFTP credentials, fingerprint and root required");
                    yield new SftpStorageProvider(host, s.port == null ? 22 : s.port, s.username, s.password,
                            s.fingerprint, s.root, 16, 8, 0, staging(type, id), s.folders);
                }
                case WEBDAV -> {
                    if (blank(s.username) || blank(s.password)) throw ApiException.invalid("WebDAV credentials required");
                    yield new WebDavStorageProvider(s.endpoint, s.username, s.password, staging(type, id), s.folders);
                }
            };
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("Invalid storage configuration");
        }
    }

    void probe(StorageProvider provider, Settings settings) {
        if (provider instanceof StagedStorageProvider staged) staged.probeStaging();
        if (provider instanceof S3StorageProvider s3) settings.buckets.forEach(s3::probe);
        else if (provider instanceof WebDavStorageProvider dav) dav.probe();
        else if (provider instanceof SmbStorageProvider smb) smb.probe(settings.buckets);
        else if (provider instanceof SftpStorageProvider ssh) ssh.probe();
        else if (provider instanceof LocalStorageProvider local) local.probe();
    }
}
