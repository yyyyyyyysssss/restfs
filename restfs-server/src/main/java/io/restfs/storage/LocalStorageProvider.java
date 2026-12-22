package io.restfs.storage;

import io.restfs.api.ApiException;
import io.restfs.support.SecureRandomUtils;

import java.io.*;
import java.security.DigestOutputStream;
import org.apache.commons.codec.digest.DigestUtils;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;

public class LocalStorageProvider implements StorageProvider {
    private final Path root;

    private final Map<String, String> folders;

    public LocalStorageProvider(String root) { this(root, Map.of()); }

    LocalStorageProvider(String root, Map<String, String> folders) {
        this.folders = folders;
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    @Override
    public StorageType type() {
        return StorageType.LOCAL;
    }

    void probe() {
        try {
            Files.createDirectories(root);
            if (!Files.isWritable(root) || !Files.isReadable(root)) throw new IOException("Not accessible");
        } catch (IOException e) {
            throw new StorageException(e);
        }
    }

    InputStream openPart(ObjectKey key, Part part) throws IOException {
        String receipt = part.etag();
        if (!Integer.toString(part.number()).equals(receipt) && !receipt.matches("[a-f0-9]{32}"))
            throw new IOException("Invalid part receipt");
        Path file = staging(key).resolve(receipt);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != part.size())
            throw new EOFException("Incomplete part");
        return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
    }

    private Path external(String bucket, String path) {
        Path dir = root.resolve(folders.getOrDefault(bucket, bucket));
        if (Files.isSymbolicLink(dir)) throw new StorageException("Invalid bucket");
        if (!path.isEmpty()) {
            StorageBrowser.validate(path);
            for (String segment : path.split("/")) {
                dir = dir.resolve(segment);
                if (Files.isSymbolicLink(dir)) throw new StorageException("Symbolic links are not allowed");
            }
        }
        return dir;
    }

    @Override public void change(Change c) {
        var source = external(c.bucket(), c.source());
        try {
            if (c.action() == Action.MKDIR) {
                if (c.path().isEmpty()) Files.createDirectories(source.getParent());
                Files.createDirectory(source);
                return;
            }
            if (c.directory() ? !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)
                    : !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw ApiException.missing("Entry");
            if (c.action() == Action.RMDIR) Files.delete(source);
            else Files.move(source, external(c.bucket(), c.target()));
        } catch (FileAlreadyExistsException ex) { throw ApiException.conflict("Name already exists"); }
        catch (DirectoryNotEmptyException ex) { throw ApiException.conflict("Folder is not empty"); }
        catch (IOException ex) { throw new StorageException(ex); }
    }

    @Override public void scan(String bucket, String path, java.util.function.Consumer<Item> accept) {
        try (var entries = Files.list(external(bucket, path))) {
            var items = entries.filter(e -> !Files.isSymbolicLink(e)).map(e -> {
                try {
                    boolean dir = Files.isDirectory(e, LinkOption.NOFOLLOW_LINKS);
                    return new Item(e.getFileName().toString(), dir, dir ? 0 : Files.size(e), Files.getLastModifiedTime(e, LinkOption.NOFOLLOW_LINKS).toMillis());
                } catch (IOException ex) { throw new StorageException(ex); }
            });
            items.forEach(accept);
        } catch (NoSuchFileException ignored) { }
        catch (IOException e) { throw new StorageException(e); }
    }

    private Path object(ObjectKey object) {
        if (object.externalPath() != null) {
            var file = external(object.bucket(), object.externalPath());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new StorageException("File unavailable");
            return file;
        }
        String key = object.safeFilename();
        Path bucket = root.resolve(folders.getOrDefault(object.bucket(), object.bucket()));
        Path first = bucket.resolve(key.substring(0, 2));
        Path second = first.resolve(key.substring(2, 4));
        Path file = second.resolve(key);
        if (Files.isSymbolicLink(bucket) || Files.isSymbolicLink(first)
                || Files.isSymbolicLink(second) || Files.isSymbolicLink(file)) {
            throw new StorageException("Symbolic links are not allowed in object paths");
        }
        return file;
    }

    private Path staging(ObjectKey key) {
        Path dir = object(key).resolveSibling(key.key() + ".parts");
        if (Files.isSymbolicLink(dir)) throw new StorageException("Invalid staging path");
        return dir;
    }

    private Path temporary(ObjectKey key) {
        return object(key).resolveSibling(key.key() + ".upload");
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        Path dir = external(dest.bucket(), dest.folder());
        Path target = dir.resolve(dest.name());
        try {
            if (dest.parents() || dest.folder().isEmpty()) Files.createDirectories(dir);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    && (!dest.replace() || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) return false;
            Path temp = Files.createTempFile(dir, ".restfs-", ".upload");
            try {
                if (Files.copy(data, temp, StandardCopyOption.REPLACE_EXISTING) != size)
                    throw new EOFException("Incomplete upload");
                if (dest.replace()) Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                else Files.move(temp, target);
                return true;
            } finally { Files.deleteIfExists(temp); }
        } catch (FileAlreadyExistsException conflict) { return false; }
        catch (IOException e) { throw new StorageException(e); }
    }

    @Override
    public String upload(ObjectKey key, String contentType, Supplier<InputStream> data, long size) {
        var target = object(key);
        var tmp = temporary(key);
        try {
            Files.createDirectories(target.getParent());
            try (var input = data.get()) {
                try (var output = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW)) {
                    if (input.transferTo(output) != size) throw new EOFException("Incomplete upload");
                }
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            return key.key();
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public void discardUpload(ObjectKey key) {
        try {
            Files.deleteIfExists(temporary(key));
            delete(key);
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public String initiate(ObjectKey key, String contentType) {
        try {
            Files.createDirectories(staging(key));
            return key.key();
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public String writePart(ObjectKey key, String uploadId, int number, Supplier<InputStream> source, long size) {
        return storePart(key, Integer.toString(number), source, size);
    }

    String writeStagedPart(ObjectKey key, Supplier<InputStream> source, long size) {
        // A stale writer on another node must not overwrite the committed attempt.
        return storePart(key, SecureRandomUtils.newObjectKey(), source, size);
    }

    private String storePart(ObjectKey key, String receipt, Supplier<InputStream> source, long size) {
        Path dir = staging(key);
        try {
            Path tmp = Files.createTempFile(dir, "part-", ".tmp");
            try (var data = source.get()) {
                if (Files.copy(data, tmp, StandardCopyOption.REPLACE_EXISTING) != size) {
                    throw new EOFException("Incomplete part");
                }
                Files.move(tmp, dir.resolve(receipt),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return receipt;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public Optional<String> complete(ObjectKey key, String uploadId, List<Part> parts, String contentType) {
        Path dir = staging(key);
        try {
            if (parts.size() == 1) {
                Files.move(dir.resolve("1"), object(key), StandardCopyOption.ATOMIC_MOVE);
                return Optional.empty();
            }
            Path tmp = Files.createTempFile(dir, "merge-", ".tmp");
            try {
                var digest = DigestUtils.getSha256Digest();
                try (var out = new DigestOutputStream(Files.newOutputStream(tmp), digest)) {
                    for (Part part : parts) {
                        long copied = Files.copy(dir.resolve(Integer.toString(part.number())), out);
                        if (copied != part.size()) throw new EOFException("Incomplete part");
                    }
                }
                Files.move(tmp, object(key), StandardCopyOption.ATOMIC_MOVE);
                return Optional.of(HexFormat.of().formatHex(digest.digest()));
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public void afterComplete(ObjectKey key, String uploadId) {
        abort(key, uploadId);
    }

    @Override
    public void abort(ObjectKey key, String uploadId) {
        Path dir = staging(key);
        try {
            if (Files.notExists(dir)) return;
            try (var entries = Files.newDirectoryStream(dir)) {
                for (Path entry : entries) Files.deleteIfExists(entry);
            }
            Files.deleteIfExists(dir);
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public Optional<Metadata> stat(ObjectKey key) {
        try {
            // Each object has an immutable, never-reused key.
            return Optional.of(new Metadata(key.key(), Files.size(object(key))));
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public InputStream open(ObjectKey key, long offset, long length) {
        RangeInputStream.endExclusive(offset, length);
        if (length == 0) return InputStream.nullInputStream();
        try {
            var input = new FileInputStream(object(key).toFile());
            try {
                if (offset != 0) input.getChannel().position(offset);
                return new RangeInputStream(input, length);
            } catch (IOException ex) {
                input.close();
                throw ex;
            }
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public Metadata put(ObjectKey key, String contentType, byte[] bytes) {
        var file = object(key);
        try {
            var temp = Files.createTempFile(file.getParent(), "derived-", ".tmp");
            try {
                Files.write(temp, bytes);
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
                return new Metadata(key.key(), bytes.length);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    @Override
    public void deleteWithVariants(ObjectKey original, Set<String> names) {
        Path file = object(original);
        try (var entries = Files.newDirectoryStream(file.getParent(), original.safeFilename() + ".thumb-*")) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (names.contains(name)) delete(new ObjectKey(original.bucket(), name));
            }
        } catch (NoSuchFileException absent) {
            // Already removed.
        } catch (IOException | DirectoryIteratorException ex) {
            throw new StorageException(ex);
        }
        delete(original);
    }

    @Override
    public void delete(ObjectKey key) {
        try {
            Files.deleteIfExists(object(key));
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }
}
