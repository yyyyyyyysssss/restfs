package io.restfs.storage;

import io.restfs.api.ApiException;

import io.restfs.support.SecureRandomUtils;
import org.apache.commons.pool2.BasePooledObjectFactory;
import org.apache.commons.pool2.PooledObject;
import org.apache.commons.pool2.impl.DefaultPooledObject;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.session.SessionHeartbeatController;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.impl.AbstractSftpClient;
import org.apache.sshd.sftp.client.impl.SftpInputStreamAsync;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.file.Path;
import java.time.Duration;
import java.security.DigestOutputStream;
import java.util.HexFormat;
import org.apache.commons.codec.digest.DigestUtils;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.function.Supplier;

public class SftpStorageProvider extends StagedStorageProvider {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private final SshClient client;
    private final GenericObjectPool<Connection> pool;
    private final String host, username, password, root;
    private final int port;
    private final Map<String, String> folders;

    public SftpStorageProvider(String host, int port,
                               String username, String password,
                               String fingerprint, String root,
                               int maxTotal,
                               int maxIdle,
                               int minIdle, Path stagingRoot) {
        this(host, port, username, password, fingerprint, root, maxTotal, maxIdle, minIdle, stagingRoot, Map.of());
    }

    SftpStorageProvider(String host, int port, String username, String password, String fingerprint,
                        String root, int maxTotal, int maxIdle, int minIdle, Path stagingRoot, Map<String, String> folders) {
        super(stagingRoot);
        this.folders = folders;
        if (host.isBlank() || username.isBlank() || password.isEmpty() || port < 1 || port > 65535
                || !fingerprint.matches("SHA256:[A-Za-z0-9+/]{43}") || !root.startsWith("/") || root.contains("..")) {
            throw new IllegalArgumentException("Invalid SFTP connection, host fingerprint or absolute root");
        }
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
        this.root = root.replaceFirst("/+$", "");
        client = SshClient.setUpDefaultClient();
        client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        client.setSignatureFactoriesNames(List.of(
                "ssh-ed25519",
                "ecdsa-sha2-nistp256",
                "ecdsa-sha2-nistp384",
                "ecdsa-sha2-nistp521",
                "rsa-sha2-512",
                "rsa-sha2-256"
        ));
        client.setServerKeyVerifier((session, address, key) -> fingerprint.equals(KeyUtils.getFingerPrint(key)));
        client.setSessionHeartbeat(SessionHeartbeatController.HeartbeatType.IGNORE, Duration.ofSeconds(30));
        client.start();

        var poolConfig = new GenericObjectPoolConfig<Connection>();
        poolConfig.setMaxTotal(maxTotal);
        poolConfig.setMaxIdle(maxIdle);
        poolConfig.setMinIdle(minIdle);
        poolConfig.setMaxWait(TIMEOUT);
        poolConfig.setTestOnBorrow(true);
        poolConfig.setTestWhileIdle(true);
        poolConfig.setTimeBetweenEvictionRuns(Duration.ofSeconds(30));
        this.pool = new GenericObjectPool<>(new BasePooledObjectFactory<>() {
            @Override
            public Connection create() throws Exception {
                return connect();
            }

            @Override
            public PooledObject<Connection> wrap(Connection conn) {
                return new DefaultPooledObject<>(conn);
            }

            @Override
            public boolean validateObject(PooledObject<Connection> p) {
                Connection conn = p.getObject();
                return conn.isAlive();
            }

            @Override
            public void destroyObject(PooledObject<Connection> p) throws Exception {
                p.getObject().close();
            }
        }, poolConfig);

    }

    @Override
    public void close() {
        pool.close();
        client.stop();
    }

    @Override
    public StorageType type() {
        return StorageType.SFTP;
    }

    private record Connection(ClientSession session, SftpClient sftp) implements Closeable {
        boolean isAlive() {
            return session != null && session.isOpen() && session.isAuthenticated()
                    && sftp != null && sftp.isOpen();
        }

        @Override
        public void close() throws IOException {
            try (session) {
                if (sftp != null) sftp.close();
            }
        }
    }

    private Connection connect() throws IOException {
        var session = client.connect(username, host, port).verify(TIMEOUT).getSession();
        try {
            session.addPasswordIdentity(password);
            session.auth().verify(TIMEOUT);
            return new Connection(session, SftpClientFactory.instance().createSftpClient(session));
        } catch (IOException | RuntimeException ex) {
            session.close(true);
            throw ex;
        }
    }

    private interface Operation<T> {
        T run(SftpClient sftp) throws IOException;
    }


    private void release(Connection conn, boolean broken) {
        if (conn == null) return;
        try {
            if (broken) {
                pool.invalidateObject(conn);
            } else {
                pool.returnObject(conn);
            }
        } catch (Exception ignored) {
        }
    }

    private <T> T execute(Operation<T> operation) {
        Connection conn = null;
        boolean broken = false;
        try {
            conn = pool.borrowObject();
            return operation.run(conn.sftp());
        } catch (SftpException ex) {
            // SFTP protocol/business error (e.g. file not found) does not break the connection
            throw new StorageException(ex);
        } catch (Exception ex) {
            broken = true;
            throw new StorageException(ex);
        } finally {
            release(conn, broken);
        }
    }

    void probe() {
        execute(sftp -> {
            if (!sftp.stat(root.isEmpty() ? "/" : root).isDirectory()) throw new IOException("Invalid SFTP root");
            return null;
        });
    }

    private String folder(String bucket) {
        String name = folders.getOrDefault(bucket, bucket);
        return name.isEmpty() ? root : root + "/" + name;
    }

    private String external(SftpClient sftp, String bucket, String path, boolean dir) throws IOException {
        String current = folder(bucket);
        if (!sftp.lstat(current.isEmpty() ? "/" : current).isDirectory()) throw new IOException("Invalid SFTP bucket");
        if (!path.isEmpty()) {
            StorageBrowser.validate(path);
            String[] names = path.split("/");
            for (int i = 0; i < names.length; i++) {
                current += "/" + names[i];
                var a = sftp.lstat(current);
                if (a.isSymbolicLink() || (dir || i < names.length - 1 ? !a.isDirectory() : !a.isRegularFile()))
                    throw new IOException("Invalid SFTP path");
            }
        }
        return current;
    }

    @Override public void change(Change c) {
        changeInFolder(c, c.path());
    }

    @Override public void moveExternal(Change c, String targetFolder) {
        changeInFolder(c, targetFolder);
    }

    private void changeInFolder(Change c, String targetFolder) {
        try {
            execute(sftp -> {
                if (c.action() == Action.MKDIR) {
                    if (c.path().isEmpty()) mkdirs(sftp, folder(c.bucket()));
                    sftp.mkdir(external(sftp, c.bucket(), c.path(), true) + "/" + c.name());
                } else {
                    String source = external(sftp, c.bucket(), c.source(), c.directory());
                    if (c.action() == Action.RMDIR) sftp.rmdir(source);
                    else sftp.rename(source, external(sftp, c.bucket(), targetFolder, true) + "/" + c.newName());
                }
                return null;
            });
        } catch (StorageException e) {
            if (e.getCause() instanceof SftpException se) {
                if (se.getStatus() == SftpConstants.SSH_FX_FILE_ALREADY_EXISTS) throw ApiException.conflict("Name already exists");
                if (se.getStatus() == SftpConstants.SSH_FX_DIR_NOT_EMPTY) throw ApiException.conflict("Folder is not empty");
            }
            throw e;
        }
    }

    @Override public void scan(String bucket, String path, java.util.function.Consumer<Item> accept) {
        execute(sftp -> {
            try {
                String directory = external(sftp, bucket, path, true);
                var listing = sftp.readDir(directory.isEmpty() ? "/" : directory);
                var items = java.util.stream.StreamSupport.stream(listing.spliterator(), false)
                        .filter(e -> !e.getAttributes().isSymbolicLink())
                        .map(e -> new Item(e.getFilename(), e.getAttributes().isDirectory(), e.getAttributes().getSize(),
                                e.getAttributes().getModifyTime() == null ? null : e.getAttributes().getModifyTime().toMillis()));
                items.forEach(accept);
            } catch (SftpException e) {
                if (!missing(e)) throw e;
            }
            return null;
        });
    }

    private String readPath(SftpClient sftp, ObjectKey key) throws IOException {
        return key.externalPath() == null ? path(key) : external(sftp, key.bucket(), key.externalPath(), false);
    }

    private String path(ObjectKey key) {
        return folder(key.bucket()) + "/" + managedLayout().path(key);
    }

    private static boolean missing(SftpException ex) {
        return ex.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE || ex.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH;
    }

    // Try the leaf first. Only walk up the tree when the parent is absent.
    private static void mkdirs(SftpClient sftp, String dir) throws IOException {
        if (dir.isEmpty()) return;
        try {
            sftp.mkdir(dir);
        } catch (SftpException ex) {
            if (missing(ex) && dir.lastIndexOf('/') > 0) {
                mkdirs(sftp, dir.substring(0, dir.lastIndexOf('/')));
                try {
                    sftp.mkdir(dir);
                    return;
                } catch (SftpException race) {
                    if (!sftp.lstat(dir).isDirectory()) throw race;
                }
            } else if (!sftp.lstat(dir).isDirectory()) {
                throw ex;
            }
        }
    }

    private static OutputStream create(SftpClient sftp, String temp) throws IOException {
        try {
            return sftp.write(temp, SftpClient.OpenMode.Write, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive);
        } catch (SftpException ex) {
            if (!missing(ex)) throw ex;
            mkdirs(sftp, temp.substring(0, temp.lastIndexOf('/')));
            return sftp.write(temp, SftpClient.OpenMode.Write, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive);
        }
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        return execute(sftp -> {
            if (dest.parents() || dest.folder().isEmpty()) mkdirs(sftp, folder(dest.bucket()));
            if (dest.parents() && !dest.folder().isEmpty()) {
                String parent = external(sftp, dest.bucket(), "", true);
                for (String segment : dest.folder().split("/")) {
                    parent += "/" + segment;
                    mkdirs(sftp, parent);
                    if (sftp.lstat(parent).isSymbolicLink()) throw new IOException("Invalid directory");
                }
            }
            String dir = external(sftp, dest.bucket(), dest.folder(), true);
            String target = dir + "/" + dest.name();
            try {
                var attr = sftp.lstat(target);
                if (!dest.replace() || !attr.isRegularFile() || attr.isSymbolicLink()) return false;
            } catch (SftpException e) { if (!missing(e)) throw e; }
            String temp = dir + "/" + SecureRandomUtils.newObjectKey() + ".upload";
            try {
                try (var out = create(sftp, temp)) {
                    if (data.transferTo(out) != size) throw new EOFException("Incomplete upload");
                }
                if (dest.replace()) sftp.rename(temp, target, SftpClient.CopyMode.Overwrite);
                else sftp.rename(temp, target);
                return true;
            } catch (IOException e) {
                remove(sftp, temp);
                if (e instanceof SftpException ex && ex.getStatus() == SftpConstants.SSH_FX_FILE_ALREADY_EXISTS)
                    return false;
                throw e;
            }
        });
    }

    private static OutputStream createUpload(SftpClient sftp, String temp) throws IOException {
        try {
            return create(sftp, temp);
        } catch (SftpException ex) {
            // A disconnected writer can leave its exclusive temporary file behind.
            // Managed keys are unique per upload. Never follow or replace symlinks.
            if (ex.getStatus() != SftpConstants.SSH_FX_FILE_ALREADY_EXISTS
                    && ex.getStatus() != SftpConstants.SSH_FX_FAILURE) throw ex;
            var attr = sftp.lstat(temp);
            if (!attr.isRegularFile() || attr.isSymbolicLink()) throw ex;
            sftp.remove(temp);
            return create(sftp, temp);
        }
    }

    @Override
    public String upload(ObjectKey key, String contentType, Supplier<InputStream> data, long size) {
        return execute(sftp -> {
            String target = path(key);
            String temp = target + ".upload";
            try (var input = data.get()) {
                try (var output = createUpload(sftp, temp)) {
                    if (input.transferTo(output) != size) throw new EOFException("Incomplete upload");
                }
            }
            sftp.rename(temp, target);
            return key.key();
        });
    }

    @Override
    public void discardUpload(ObjectKey key) {
        execute(sftp -> {
            remove(sftp, path(key) + ".upload");
            remove(sftp, path(key));
            return null;
        });
    }

    // Pre-staging uploads have the object key as their ID and parts on the SFTP server.
    @Override
    public String writePart(ObjectKey key, String uploadId, int number, long offset, Supplier<InputStream> data, long size) {
        if (!key.key().equals(uploadId)) return super.writePart(key, uploadId, number, offset, data, size);
        return execute(sftp -> {
            // Lease retries write separate files. Only the committed receipt participates in the merge.
            String tag = SecureRandomUtils.newObjectKey();
            try (var input = data.get(); var output = sftp.write(path(key) + ".parts/" + tag)) {
                if (input.transferTo(output) != size) throw new EOFException("Incomplete SFTP part");
            }
            return tag;
        });
    }

    @Override
    public Optional<String> complete(ObjectKey key, String uploadId, List<Part> parts, String contentType) {
        if (!key.key().equals(uploadId)) return super.complete(key, uploadId, parts, contentType);
        return execute(sftp -> {
            String file = path(key);
            String dir = file + ".parts/";
            String temp = dir + SecureRandomUtils.newObjectKey();
            for (Part part : parts) {
                if (!part.etag().matches("[a-f0-9]{32}")) throw new IOException("Invalid SFTP receipt");
            }
            if (parts.size() == 1) {
                sftp.rename(dir + parts.getFirst().etag(), file);
                return Optional.empty();
            } else {
                var digest = DigestUtils.getSha256Digest();
                try (var output = new DigestOutputStream(sftp.write(temp), digest)) {
                    for (Part part : parts) {
                        try (var input = sftp.read(dir + part.etag())) {
                            if (input.transferTo(output) != part.size()) throw new EOFException("Incomplete SFTP part");
                        }
                    }
                }
                sftp.rename(temp, file);
                return Optional.of(HexFormat.of().formatHex(digest.digest()));
            }
        });
    }

    @Override
    public void abort(ObjectKey key, String uploadId) {
        if (!key.key().equals(uploadId)) {
            super.abort(key, uploadId);
            return;
        }
        execute(sftp -> {
            String dir = path(key) + ".parts";
            try {
                if (!sftp.lstat(dir).isDirectory()) throw new IOException("Invalid SFTP directory");
                for (var entry : sftp.readDir(dir)) {
                    String name = entry.getFilename();
                    if (name.matches("[a-f0-9]{32}")) remove(sftp, dir + "/" + name);
                }
                sftp.rmdir(dir);
            } catch (SftpException ex) {
                if (!missing(ex)) throw ex;
            }
            return null;
        });
    }

    @Override
    public Optional<Metadata> stat(ObjectKey key) {
        return execute(sftp -> {
            try {
                return Optional.of(new Metadata(key.key(), sftp.lstat(readPath(sftp, key)).getSize()));
            } catch (SftpException ex) {
                if (!missing(ex)) throw ex;
                return Optional.empty();
            }
        });
    }

    @Override
    public InputStream open(ObjectKey key, long offset, long length) {
        long end = RangeInputStream.endExclusive(offset, length);
        if (length == 0) return InputStream.nullInputStream();
        Connection conn = null;
        try {
            conn = pool.borrowObject();
            var sftp = conn.sftp();
            var input = readRange(sftp, readPath(sftp, key), offset, end);
            Connection leased = conn;
            return new RangeInputStream(new FilterInputStream(input) {
                private boolean broken;

                @Override
                public int read() throws IOException {
                    try {
                        return super.read();
                    } catch (IOException ex) {
                        broken = true;
                        throw ex;
                    }
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    try {
                        return super.read(b, off, len);
                    } catch (IOException ex) {
                        broken = true;
                        throw ex;
                    }
                }

                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } catch (IOException ex) {
                        broken = true;
                        throw ex;
                    } finally {
                        release(leased, broken);
                    }
                }
            }, length);
        } catch (SftpException ex) {
            release(conn, false); // 业务异常不销毁连接
            throw new StorageException(ex);
        } catch (Exception ex) {
            release(conn, true);
            throw new StorageException(ex);
        }
    }

    static InputStream readRange(SftpClient sftp, String path, long offset, long end) throws IOException {
        // MINA pipelines READ packets from the requested offset. Supply the known end to avoid a STAT.
        int packet = 32 * 1024;
        if (end - offset > packet && sftp instanceof AbstractSftpClient client) {
            var handle = client.open(path, SftpClient.OpenMode.Read);
            // MINA queues a READ while requestOffset <= its supplied bound.
            return new SftpInputStreamAsync(client, packet, offset, end - 1, path, handle);
        }
        var channel = sftp.openRemoteFileChannel(path, SftpClient.OpenMode.Read);
        try {
            if (offset != 0) channel.position(offset);
            return Channels.newInputStream(channel);
        } catch (IOException | RuntimeException ex) {
            channel.close();
            throw ex;
        }
    }

    private static void remove(SftpClient sftp, String file) throws IOException {
        try {
            sftp.remove(file);
        } catch (SftpException ex) {
            if (!missing(ex)) throw ex;
        }
    }

    @Override
    public Metadata put(ObjectKey key, String contentType, byte[] bytes) {
        return execute(sftp -> {
            String file = path(key);
            String temp = file + "." + SecureRandomUtils.newObjectKey();
            try {
                try (var output = sftp.write(temp)) {
                    output.write(bytes);
                }
                sftp.rename(temp, file);
                return new Metadata(key.key(), bytes.length);
            } catch (IOException ex) {
                try {
                    remove(sftp, temp);
                } catch (IOException cleanup) {
                    ex.addSuppressed(cleanup);
                }
                throw ex;
            }
        });
    }

    @Override
    public void deleteWithVariants(ObjectKey original, Set<String> names) {
        execute(sftp -> {
            String file = path(original);
            String dir = file.substring(0, file.lastIndexOf('/'));
            var found = new java.util.ArrayList<String>();
            try {
                for (var entry : sftp.readDir(dir)) {
                    if (names.contains(entry.getFilename())) found.add(entry.getFilename());
                }
            } catch (SftpException ex) {
                if (missing(ex)) return null;
                if (ex.getStatus() != SftpConstants.SSH_FX_PERMISSION_DENIED) throw ex;
                // Write-only directories cannot be enumerated.
                found.clear();
                found.addAll(names);
            }
            for (String name : found) remove(sftp, path(original.sibling(name)));
            remove(sftp, file);
            return null;
        });
    }

    @Override
    public void delete(ObjectKey key) {
        execute(sftp -> {
            remove(sftp, readPath(sftp, key));
            return null;
        });
    }
}
