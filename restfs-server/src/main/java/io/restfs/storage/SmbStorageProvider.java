package io.restfs.storage;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.share.DiskEntry;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import io.restfs.api.ApiException;
import io.restfs.support.SecureRandomUtils;

import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.hierynomus.msdtyp.AccessMask.*;
import static com.hierynomus.msfscc.FileAttributes.*;
import static com.hierynomus.mssmb2.SMB2CreateDisposition.*;
import static com.hierynomus.mssmb2.SMB2CreateOptions.FILE_OPEN_REPARSE_POINT;

/** One multiplexed connection per share, with a shared instance-wide concurrency budget. Each operation owns its file handle. */
final class SmbStorageProvider implements StorageProvider {
    private final String root;
    private final Map<String, String> folders;
    private final Map<String, SmbConnections> routes;
    private final SmbConnections single;

    SmbStorageProvider(String host, int port, String shareName, String domain, String username,
                       String password, String root, Map<String, String> folders, boolean signingRequired) {
        this(host, port, shareName, domain, username, password, root, folders, signingRequired, List.of());
    }

    SmbStorageProvider(String host, int port, String shareName, String domain, String username,
                       String password, String root, Map<String, String> folders, boolean signingRequired,
                       List<String> buckets) {
        this.root = relative(Objects.toString(root, "").replaceAll("^/+|/+$", ""));
        this.folders = Map.copyOf(folders);
        var slots = new java.util.concurrent.Semaphore(16, true);
        java.util.function.Function<String, SmbConnections> connect = name -> {
            if (!validShare(name)) throw ApiException.invalid("Invalid SMB share name");
            var auth = new AuthenticationContext(username, password.toCharArray(), Objects.toString(domain, ""));
            return new SmbConnections(() -> new SMBClient(config(signingRequired)),
                    host, port, name, auth, slots, java.time.Duration.ofSeconds(15));
        };
        if (StorageFactory.blank(shareName)) {
            if (buckets.isEmpty()) throw ApiException.invalid("Select SMB shares");
            single = null;
            routes = buckets.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                    b -> b, b -> connect.apply(folders.getOrDefault(b, b))));
        } else {
            folders.values().stream().filter(s -> !s.isEmpty()).forEach(SmbStorageProvider::component);
            single = connect.apply(shareName);
            routes = Map.of();
        }
    }

    static boolean validShare(String name) {
        return name != null && name.length() <= 255 && !name.equalsIgnoreCase("IPC$") && validName(name);
    }

    private SmbConnections connections(String bucket) {
        if (single != null) return single;
        var route = routes.get(bucket);
        if (route == null) throw ApiException.invalid("Unknown SMB storage space");
        return route;
    }

    static SmbConfig config(boolean signingRequired) {
        return SmbConfig.builder().withDfsEnabled(false).withSigningRequired(signingRequired)
                .withTimeout(60, TimeUnit.SECONDS).withSoTimeout(120, TimeUnit.SECONDS).build();
    }

    @Override public StorageType type() { return StorageType.SMB; }
    @Override public void close() {
        if (single != null) single.close();
        routes.values().forEach(SmbConnections::close);
    }

    @FunctionalInterface private interface Operation<T> { T run(DiskShare disk) throws IOException; }

    private <T> T execute(String bucket, Operation<T> operation) {
        return execute(bucket, operation, () -> false);
    }

    private <T> T execute(String bucket, Operation<T> operation, BooleanSupplier retry) {
        for (int attempt = 0; ; attempt++) {
            try (var lease = connections(bucket).acquire()) {
                try {
                    return operation.run(lease.disk());
                } catch (IOException | RuntimeException failure) {
                    if (SmbConnections.transientFailure(failure)) lease.invalidate(failure);
                    throw failure;
                }
            } catch (ApiException | StorageException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                if (attempt == 0 && SmbConnections.transientFailure(e) && retry.getAsBoolean()) continue;
                if (e instanceof SMBApiException api) {
                    if (api.getStatus() == NtStatus.STATUS_OBJECT_NAME_COLLISION)
                        throw ApiException.conflict("Name already exists");
                    if (api.getStatus() == NtStatus.STATUS_DIRECTORY_NOT_EMPTY)
                        throw ApiException.conflict("Folder is not empty");
                }
                throw new StorageException(e);
            }
        }
    }

    private static boolean missing(SMBApiException e) {
        return e.getStatus() == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND
                || e.getStatus() == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND;
    }

    private static boolean validName(String name) {
        return StorageBrowser.valid(name.toLowerCase(Locale.ROOT)) && !name.matches(".*[<>\"|?*].*");
    }

    private static String component(String name) {
        if (!validName(name))
            throw ApiException.invalid("Invalid SMB name");
        return name;
    }

    private static String relative(String path) {
        if (path.isEmpty()) return "";
        StorageBrowser.validate(path);
        for (String name : path.split("/")) component(name);
        return path.replace('/', '\\');
    }

    private static String join(String parent, String name) {
        if (name.isEmpty()) return parent;
        return parent.isEmpty() ? name : parent + "\\" + name;
    }

    private String folder(String bucket) {
        ObjectKey.validateBucket(bucket);
        return single == null ? root : join(root, folders.getOrDefault(bucket, bucket));
    }

    private String path(ObjectKey key) {
        if (key.externalPath() != null) return join(folder(key.bucket()), relative(key.externalPath()));
        return join(folder(key.bucket()), managedLayout().path(key).replace('/', '\\'));
    }

    private static String parent(String path) {
        return path.substring(0, Math.max(0, path.lastIndexOf('\\')));
    }

    private static void rejectLink(DiskEntry entry) {
        long flags = entry.getFileInformation().getBasicInformation().getFileAttributes();
        if ((flags & FILE_ATTRIBUTE_REPARSE_POINT.getValue()) != 0)
            throw new StorageException("SMB reparse points are not supported");
    }

    private static void directories(DiskShare disk, String path, boolean create) {
        if (path.isEmpty()) return;
        String current = "";
        for (String name : path.split("\\\\")) {
            current = join(current, name);
            try (var dir = disk.openDirectory(current, EnumSet.of(FILE_READ_ATTRIBUTES), null,
                    SMB2ShareAccess.ALL, create ? FILE_OPEN_IF : FILE_OPEN, EnumSet.of(FILE_OPEN_REPARSE_POINT))) {
                rejectLink(dir);
            }
        }
    }

    void probe(List<String> buckets) {
        if (single == null) {
            for (String bucket : buckets) execute(bucket, disk -> {
                directories(disk, root, false);
                return null;
            }, () -> true);
            return;
        }
        execute(buckets.getFirst(), disk -> {
            directories(disk, root, false);
            for (String bucket : buckets) {
                try { directories(disk, folder(bucket), false); }
                catch (SMBApiException e) { if (!missing(e)) throw e; }
            }
            return null;
        }, () -> true);
    }

    private static File file(DiskShare disk, String path, Set<AccessMask> access,
                             SMB2CreateDisposition disposition, Set<SMB2ShareAccess> sharing) {
        var handle = disk.openFile(path, access, null, sharing, disposition, EnumSet.of(FILE_OPEN_REPARSE_POINT));
        try {
            if (disposition == FILE_OPEN) rejectLink(handle);
            return handle;
        } catch (RuntimeException e) {
            handle.close();
            throw e;
        }
    }

    @Override public void scan(String bucket, String path, Consumer<Item> accept) {
        boolean[] emitted = {false};
        execute(bucket, disk -> {
            String dir = join(folder(bucket), relative(path));
            try {
                directories(disk, dir, false);
                try (var listing = disk.openDirectory(dir, EnumSet.of(FILE_LIST_DIRECTORY), null,
                        SMB2ShareAccess.ALL, FILE_OPEN, EnumSet.of(FILE_OPEN_REPARSE_POINT))) {
                    for (var entry : listing) {
                        long flags = entry.getFileAttributes();
                        String name = entry.getFileName();
                        if ((flags & FILE_ATTRIBUTE_REPARSE_POINT.getValue()) != 0
                                || !validName(name)) continue;
                        emitted[0] = true;
                        accept.accept(new Item(name, (flags & FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0,
                                entry.getEndOfFile(), entry.getLastWriteTime().toEpochMillis()));
                    }
                }
            } catch (SMBApiException e) { if (!missing(e)) throw e; }
            return null;
        }, () -> {
            if (!emitted[0]) return true;
            if (!(accept instanceof DirectoryCache.Restartable listing)) return false;
            listing.reset();
            return true;
        });
    }

    @Override public void change(Change change) {
        changeInFolder(change, change.path());
    }

    @Override public void moveExternal(Change change, String targetFolder) {
        changeInFolder(change, targetFolder);
    }

    private void changeInFolder(Change change, String targetFolder) {
        execute(change.bucket(), disk -> {
            String dir = join(folder(change.bucket()), relative(change.path()));
            directories(disk, dir, change.action() == Action.MKDIR && change.path().isEmpty());
            String source = join(dir, component(change.name()));
            if (change.action() == Action.MKDIR) {
                disk.mkdir(source);
                return null;
            }
            var access = EnumSet.of(DELETE, FILE_READ_ATTRIBUTES);
            try (DiskEntry entry = change.directory()
                    ? disk.openDirectory(source, access, null, SMB2ShareAccess.ALL, FILE_OPEN, EnumSet.of(FILE_OPEN_REPARSE_POINT))
                    : file(disk, source, access, FILE_OPEN, SMB2ShareAccess.ALL)) {
                if (change.directory()) rejectLink(entry);
                if (change.action() == Action.RMDIR) entry.deleteOnClose();
                else {
                    String target = join(folder(change.bucket()), relative(targetFolder));
                    if (!target.equals(dir)) directories(disk, target, false);
                    entry.rename(join(target, component(change.newName())), false);
                }
            }
            return null;
        });
    }

    private static void write(File file, InputStream source, long offset, long size) throws IOException {
        RangeInputStream.endExclusive(offset, size);
        byte[] buffer = new byte[(int) Math.min(size, 256 * 1024)];
        while (size > 0) {
            int n = source.readNBytes(buffer, 0, (int) Math.min(size, buffer.length));
            if (n == 0) throw new EOFException("Incomplete SMB upload");
            if (file.write(buffer, offset, 0, n) != n) throw new IOException("Short SMB write");
            offset += n;
            size -= n;
        }
        if (source.read() != -1) throw new IOException("Excess SMB upload data");
        file.flush();
    }

    private boolean publish(String bucket, String target, String tmp, InputStream source, long size, boolean parents, boolean replace) {
        return execute(bucket, disk -> {
            directories(disk, parent(target), parents);
            try (var handle = file(disk, tmp, EnumSet.of(GENERIC_WRITE, DELETE), FILE_CREATE, Set.of())) {
                boolean renaming = false;
                try {
                    // A lost session should not strand a random browser/thumbnail temporary file.
                    handle.deleteOnClose();
                    write(handle, source, 0, size);
                    handle.setFileInformation(new com.hierynomus.msfscc.fileinformation.FileDispositionInformation(false));
                    renaming = true;
                    handle.rename(target, replace);
                    return true;
                } catch (IOException | RuntimeException e) {
                    // A lost rename acknowledgement may leave this handle pointing at the published file.
                    if (!renaming || e instanceof SMBApiException && !SmbConnections.transientFailure(e)) {
                        try { handle.deleteOnClose(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
                    }
                    if (!replace && e instanceof SMBApiException smb
                            && smb.getStatus() == NtStatus.STATUS_OBJECT_NAME_COLLISION) return false;
                    throw e;
                }
            }
        });
    }

    @Override public boolean createFile(Destination dest, InputStream data, long size, String type) {
        String target = join(folder(dest.bucket()), relative(dest.path()));
        String tmp = join(parent(target), SecureRandomUtils.newObjectKey() + ".tmp");
        return publish(dest.bucket(), target, tmp, data, size,
                dest.parents() || dest.folder().isEmpty(), dest.replace());
    }

    @Override public String upload(ObjectKey key, String type, Supplier<InputStream> data, long size) {
        try (var in = data.get()) {
            String target = path(key);
            if (!publish(key.bucket(), target, target + ".tmp", in, size, true, false))
                throw ApiException.conflict("Name already exists");
            return key.key();
        } catch (IOException e) { throw new StorageException(e); }
    }

    @Override public void discardUpload(ObjectKey key) {
        // The pending file row survives a crash between creating and renaming the temporary file.
        remove(key.bucket(), path(key) + ".tmp");
        delete(key);
    }

    @Override public Metadata put(ObjectKey key, String type, byte[] bytes) {
        String target = path(key);
        String tmp = join(parent(target), SecureRandomUtils.newObjectKey() + ".tmp");
        publish(key.bucket(), target, tmp, new ByteArrayInputStream(bytes), bytes.length, true, true);
        return new Metadata(key.key(), bytes.length);
    }

    private String temporary(ObjectKey key, String id) {
        if (!key.safeFilename().equals(id)) throw new StorageException("Invalid SMB upload");
        return path(key) + ".upload";
    }

    @Override public String initiate(ObjectKey key, String type) {
        return execute(key.bucket(), disk -> {
            String tmp = temporary(key, key.key());
            directories(disk, parent(tmp), true);
            try (var handle = file(disk, tmp, EnumSet.of(GENERIC_WRITE), FILE_CREATE, Set.of())) {
                return key.key();
            } catch (SMBApiException failure) {
                // An idempotent creation retry must not truncate the original upload.
                if (failure.getStatus() != NtStatus.STATUS_OBJECT_NAME_COLLISION) throw failure;
                return key.key();
            }
        });
    }

    @Override public String writePart(ObjectKey key, String id, int number, long offset,
                                      Supplier<InputStream> data, long size) {
        return execute(key.bucket(), disk -> {
            String tmp = temporary(key, id);
            directories(disk, parent(tmp), false);
            // OPEN only: late requests must never recreate an aborted or published upload.
            try (var handle = file(disk, tmp, EnumSet.of(GENERIC_WRITE, FILE_READ_ATTRIBUTES), FILE_OPEN,
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE));
                 var in = data.get()) {
                write(handle, in, offset, size);
                return SecureRandomUtils.newObjectKey();
            }
        });
    }

    @Override public Optional<String> complete(ObjectKey key, String id, List<Part> parts, String type) {
        return execute(key.bucket(), disk -> {
            String tmp = temporary(key, id);
            directories(disk, parent(tmp), false);
            // The session already verified every part. Fence outstanding writers before publication.
            try (var handle = file(disk, tmp, EnumSet.of(DELETE, FILE_READ_ATTRIBUTES), FILE_OPEN, Set.of())) {
                long size = parts.stream().mapToLong(Part::size).sum();
                if (handle.getFileInformation().getStandardInformation().getEndOfFile() != size)
                    throw new StorageException("SMB upload size mismatch");
                handle.rename(path(key), false);
                return Optional.empty();
            }
        });
    }

    @Override public void abort(ObjectKey key, String id) { remove(key.bucket(), temporary(key, id)); }

    @Override public Optional<Metadata> stat(ObjectKey key) {
        return execute(key.bucket(), disk -> {
            String target = path(key);
            try {
                directories(disk, parent(target), false);
                try (var handle = file(disk, target, EnumSet.of(FILE_READ_ATTRIBUTES), FILE_OPEN, SMB2ShareAccess.ALL)) {
                    if (key.externalPath() == null)
                        return Optional.of(new Metadata(key.key(), handle.getFileInformation().getStandardInformation().getEndOfFile()));
                    var version = Version.of(handle);
                    return Optional.of(new Metadata(version.etag(), version.size(), null, version.index() != 0));
                }
            } catch (SMBApiException e) {
                if (!missing(e)) throw e;
                return Optional.empty();
            }
        }, () -> true);
    }

    private record Version(long index, long size, long created, long modified, long changed) {
        String etag() {
            return org.apache.commons.codec.digest.DigestUtils.sha256Hex(
                    index + ":" + size + ":" + created + ":" + modified + ":" + changed);
        }

        static Version of(File handle) {
            var info = handle.getFileInformation();
            var basic = info.getBasicInformation();
            return new Version(info.getInternalInformation().getIndexNumber(),
                    info.getStandardInformation().getEndOfFile(), basic.getCreationTime().getWindowsTimeStamp(),
                    basic.getLastWriteTime().getWindowsTimeStamp(), basic.getChangeTime().getWindowsTimeStamp());
        }
    }

    private static final class ReadHandle implements AutoCloseable {
        final SmbConnections.Lease lease;
        final File file;
        final Version version;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

        ReadHandle(SmbConnections.Lease lease, File file, Version version) {
            this.lease = lease;
            this.file = file;
            this.version = version;
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try { file.close(); } finally { lease.close(); }
        }
    }

    private ReadHandle reader(String bucket, String target) throws IOException {
        var lease = connections(bucket).acquire();
        try {
            directories(lease.disk(), parent(target), false);
            // Deny concurrent in-place changes while this handle supplies response bytes.
            var file = file(lease.disk(), target, EnumSet.of(GENERIC_READ), FILE_OPEN,
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ));
            try {
                return new ReadHandle(lease, file, Version.of(file));
            } catch (RuntimeException e) {
                file.close();
                throw e;
            }
        } catch (RuntimeException e) {
            if (SmbConnections.transientFailure(e)) lease.invalidate(e);
            lease.close();
            throw e;
        }
    }

    @Override public InputStream open(ObjectKey key, long offset, long length) {
        return openVersion(key, offset, length, null);
    }

    @Override public InputStream openVersion(ObjectKey key, long offset, long length, String expected) {
        RangeInputStream.endExclusive(offset, length);
        String target = path(key);
        for (int attempt = 0; ; attempt++) {
            try {
                var handle = reader(key.bucket(), target);
                if (expected != null && !expected.equals(handle.version.etag())) {
                    handle.close();
                    throw ApiException.conflict("SMB object changed before read");
                }
                return new RangeInputStream(new RemoteInput(key.bucket(), target, offset, handle), length);
            } catch (ApiException e) {
                throw e;
            } catch (IOException | RuntimeException failure) {
                if (attempt != 0 || !SmbConnections.transientFailure(failure)) throw new StorageException(failure);
            }
        }
    }

    private final class RemoteInput extends InputStream {
        private final String bucket, target;
        private long position;
        private volatile ReadHandle current;
        private boolean resumed;

        RemoteInput(String bucket, String target, long position, ReadHandle current) {
            this.bucket = bucket;
            this.target = target;
            this.position = position;
            this.current = current;
        }

        @Override public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
        }

        @Override public int read(byte[] bytes, int start, int count) throws IOException {
            for (ReadHandle reading; (reading = current) != null;) {
                try {
                    int n = reading.file.read(bytes, position, start, count);
                    if (n <= 0) throw new EOFException("Incomplete SMB read");
                    position += n;
                    return n;
                } catch (RuntimeException e) {
                    if (!SmbConnections.transientFailure(e)) throw new IOException(e);
                    reading.lease.invalidate(e);
                    if (resumed || reading.version.index == 0 || current != reading) throw new IOException(e);
                    resumed = true;
                    try { reading.close(); } catch (RuntimeException ignored) { /* stale handle */ }
                    ReadHandle replacement;
                    try { replacement = reader(bucket, target); }
                    catch (RuntimeException failure) { throw new IOException(failure); }
                    synchronized (this) {
                        if (current == reading && reading.version.equals(replacement.version)) {
                            current = replacement;
                            continue;
                        }
                    }
                    replacement.close();
                    throw new IOException("SMB file changed or stream closed during read");
                }
            }
            throw new IOException("SMB stream closed");
        }

        @Override public void close() {
            ReadHandle old;
            synchronized (this) {
                old = current;
                current = null;
            }
            if (old != null) old.close();
        }
    }

    private void remove(String bucket, String target) {
        execute(bucket, disk -> {
            try {
                directories(disk, parent(target), false);
                try (var handle = file(disk, target, EnumSet.of(DELETE, FILE_READ_ATTRIBUTES), FILE_OPEN, Set.of())) {
                    handle.deleteOnClose();
                }
            } catch (SMBApiException e) { if (!missing(e)) throw e; }
            return null;
        });
    }

    @Override public void delete(ObjectKey key) { remove(key.bucket(), path(key)); }

    @Override public void deleteWithVariants(ObjectKey original, Set<String> names) {
        // Avoid a network round trip per possible thumbnail when no variants exist.
        String dir = parent(path(original));
        var found = execute(original.bucket(), disk -> {
            try {
                directories(disk, dir, false);
                var matches = new ArrayList<String>();
                try (var listing = disk.openDirectory(dir, EnumSet.of(FILE_LIST_DIRECTORY), null,
                        SMB2ShareAccess.ALL, FILE_OPEN, EnumSet.of(FILE_OPEN_REPARSE_POINT))) {
                    for (var entry : listing) {
                        if (names.contains(entry.getFileName())) matches.add(entry.getFileName());
                    }
                }
                return matches;
            } catch (SMBApiException e) {
                if (missing(e)) return List.<String>of();
                if (e.getStatus() == NtStatus.STATUS_ACCESS_DENIED) return List.copyOf(names);
                throw e;
            }
        });
        for (String name : found) delete(original.sibling(name));
        delete(original);
    }
}
