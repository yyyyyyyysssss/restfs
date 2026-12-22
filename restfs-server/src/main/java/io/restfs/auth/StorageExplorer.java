package io.restfs.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.restfs.access.FileAccessHandler;
import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import io.restfs.file.*;
import io.restfs.storage.*;
import io.restfs.upload.UploadSession;
import io.restfs.upload.UploadSessionMapper;
import io.restfs.upload.UploadStatus;
import io.restfs.support.SecureRandomUtils;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/admin/storages/{id}/objects")
@RequiredArgsConstructor
class StorageExplorer {
    private final StorageRegistry registry;
    private final AppRegistry apps;
    private final FileObjectMapper files;
    private final UploadSessionMapper sessions;
    private final DirectoryUpload chunks;
    private final FileAccessHandler access;

    record Entry(String name, boolean directory, long size, String filename, String contentType, String fileId, boolean reserved, Long modifiedAt) {}
    record Page(List<Entry> items, String next, Set<StorageBrowser.Action> actions) {}

    @GetMapping
    Page list(@PathVariable String id, @RequestParam String bucket,
                             @RequestParam(defaultValue="") String path, @RequestParam(required=false) String cursor,
                             @RequestParam(defaultValue="100") int limit,
                             @RequestParam(defaultValue="false") boolean refresh) {
        if (limit < 1 || limit > 100) throw ApiException.invalid("Limit must be between 1 and 100");
        if (!path.isEmpty()) StorageBrowser.validate(path);
        registry.bucket(id, bucket);
        var storage = registry.require(id);
        var page = storage.browse(bucket, path, cursor, limit, refresh);
        var names = page.items().stream().filter(item -> !item.directory()).map(StorageBrowser.Item::name).toList();
        var managed = metadata(id, bucket, names);
        var items = page.items().stream().map(item -> {
            if (item.directory()) return new Entry(item.name(), true, 0, item.name(), null, null, false, item.modifiedAt());
            String relative = path.isEmpty() ? item.name() : path + "/" + item.name();
            return entry(storage, bucket, relative, item.name(), item.size(), item.modifiedAt(), managed.get(item.name()), null);
        }).toList();
        var actions = EnumSet.allOf(StorageBrowser.Action.class);
        if (storage.type() == StorageType.S3) actions.remove(StorageBrowser.Action.RENAME);
        if (storage.type() == StorageType.WEBDAV) actions.remove(StorageBrowser.Action.RMDIR);
        return new Page(items, page.next(), actions);
    }

    // Resolve one directory page in a single query. A matching basename alone is insufficient.
    private Map<String, FileObject> metadata(String id, String bucket, List<String> names) {
        var keys = names.stream().filter(ObjectKey::managed).toList();
        if (keys.isEmpty()) return Map.of();
        return files.selectList(Wrappers.lambdaQuery(FileObject.class)
                .select(FileObject::getStatus, FileObject::getObjectKey, FileObject::getOriginalName, FileObject::getContentType, FileObject::getFileId)
                .eq(FileObject::getStorageId, id).eq(FileObject::getBucketName, bucket)
                .isNull(FileObject::getExternalPath)
                .in(FileObject::getObjectKey, keys)).stream().collect(Collectors.toMap(FileObject::getObjectKey, file -> file));
    }

    private boolean managedPath(StorageProvider storage, String bucket, String path, String name) {
        if (!ObjectKey.managed(name)) return false;
        String expected = switch (storage.type()) {
            case LOCAL, SFTP -> name.substring(0, 2) + "/" + name.substring(2, 4) + "/" + name;
            case S3 -> name;
            case WEBDAV -> bucket + "/" + name;
        };
        return path.equals(expected);
    }

    // A hash-like filename is legal on a NAS. Protect only owned paths and internal thumbnails.
    private boolean reserved(String id, String bucket, String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (ObjectKey.thumbnail(name)) return true;
        if (!managedPath(registry.require(id), bucket, path, name)) return false;
        if (metadata(id, bucket, List.of(name)).containsKey(name)) return true;
        // During multipart completion the physical object can exist before its file record.
        return sessions.exists(Wrappers.lambdaQuery(UploadSession.class)
                .eq(UploadSession::getStorageId, id).eq(UploadSession::getBucketName, bucket)
                .eq(UploadSession::getObjectKey, name)
                .notIn(UploadSession::getStatus, UploadStatus.COMPLETED, UploadStatus.ABORTED, UploadStatus.EXPIRED));
    }

    private Entry entry(StorageProvider storage, String bucket, String path, String name, long size, Long modifiedAt,
                        FileObject saved, StorageProvider.Metadata meta) {
        boolean owned = saved != null && managedPath(storage, bucket, path, name);
        // Keep the managed ID available for an idempotent delete retry.
        if (!owned || (saved.getStatus() != FileStatus.READY && saved.getStatus() != FileStatus.DELETING)) saved = null;
        String filename = saved == null ? name : saved.getOriginalName();
        String type = saved == null ? null : saved.getContentType();
        if (type == null || type.isBlank() || type.split(";", 2)[0].strip().equalsIgnoreCase("application/octet-stream")) {
            type = MediaTypeFactory.getMediaType(filename).map(Object::toString).orElse("application/octet-stream");
            if (type.equals("application/octet-stream") && (storage.type() == StorageType.LOCAL || storage.type() == StorageType.S3))
                type = probeType(storage, new ObjectKey(bucket, name, path), size, meta);
        }
        return new Entry(name, false, size, filename, type, saved == null ? null : saved.getFileId(), owned || ObjectKey.thumbnail(name), modifiedAt);
    }

    private String probeType(StorageProvider storage, ObjectKey key, long size, StorageProvider.Metadata meta) {
        // ListObjectsV2 omits Content-Type. Only HEAD unresolved keys and reuse describe's HEAD.
        if (storage.type() == StorageType.S3) {
            try {
                if (meta == null) meta = storage.stat(key).orElse(null);
                if (meta == null) return "application/octet-stream";
                if (meta.contentType() != null && !meta.contentType().isBlank()) {
                    var type = MediaType.parseMediaType(meta.contentType());
                    if (type.isConcrete() && !MediaType.APPLICATION_OCTET_STREAM.includes(type))
                        return type.toString();
                }
            } catch (StorageException unavailable) {
                return "application/octet-stream";
            } catch (IllegalArgumentException invalidType) {
                // Malformed object metadata. Try the file signature instead.
            }
        }
        if (size == 0) return "application/octet-stream";
        try (var in = storage.open(key, 0, Math.min(32, size))) {
            byte[] header = in.readNBytes(32);
            String signature = new String(header, StandardCharsets.ISO_8859_1);
            if (signature.startsWith("\u001aE\u00df\u00a3") && signature.contains("webm")) return "video/webm";
            if (signature.startsWith("\u00ff\u00d8\u00ff")) return "image/jpeg";
            if (signature.startsWith("BM")) return "image/bmp";
            if (signature.startsWith("fLaC")) return "audio/flac";
            if (signature.startsWith("RIFF")) {
                if (signature.startsWith("WEBP", 8)) return "image/webp";
                if (signature.startsWith("WAVE", 8)) return "audio/wav";
                if (signature.startsWith("AVI ", 8)) return "video/x-msvideo";
            }
            if (signature.startsWith("ftyp", 4) && header.length >= 12) {
                return switch (signature.substring(8, 12)) {
                    case "avif", "avis" -> "image/avif";
                    case "M4A " -> "audio/mp4";
                    case "qt  " -> "video/quicktime";
                    case "isom", "iso2", "mp41", "mp42", "avc1", "M4V " -> "video/mp4";
                    default -> "application/octet-stream";
                };
            }
            if (signature.startsWith("ID3")) return "audio/mpeg";
            if (signature.startsWith("%PDF-")) return "application/pdf";
            return Objects.requireNonNullElse(URLConnection.guessContentTypeFromStream(
                    new ByteArrayInputStream(header)), "application/octet-stream");
        } catch (IOException | StorageException unavailable) {
            return "application/octet-stream";
        }
    }

    private FileObject describe(String id, String bucket, String path) {
        StorageBrowser.validate(path);
        registry.bucket(id, bucket);
        String name = path.substring(path.lastIndexOf('/') + 1);
        String key = DigestUtils.sha256Hex(path);
        var meta = registry.require(id).stat(new ObjectKey(bucket, key, path))
                .orElseThrow(() -> ApiException.missing("Object"));
        var info = entry(registry.require(id), bucket, path, name, meta.size(), null,
                metadata(id, bucket, List.of(name)).get(name), meta);
        var file = new FileObject();
        file.setStorageId(id);
        file.setBucketName(bucket);
        file.setExternalPath(path);
        file.setObjectKey(key);
        file.setFileId(SecureRandomUtils.newId());
        file.setOriginalName(info.filename());
        file.setContentType(info.contentType());
        file.setFileSize(meta.size());
        file.setChecksumAlgorithm(ChecksumAlgorithm.SHA256);
        file.setEtag(DigestUtils.sha256Hex(key + ":" + meta.etag() + ":" + meta.size()));
        file.setVisibility(FileVisibility.PRIVATE);
        file.setStatus(FileStatus.READY);
        file.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        file.setUpdatedAt(file.getCreatedAt());
        return file;
    }

    @GetMapping("/content")
    ResponseEntity<StreamingResponseBody> read(HttpServletRequest request, @PathVariable String id,
            @RequestParam String bucket, @RequestParam String path, @RequestParam(defaultValue="false") boolean download) {
        var file = describe(id, bucket, path);
        return access.read(request, file, download || !file.getContentType().split(";", 2)[0].strip().toLowerCase(Locale.ROOT).matches(
                "image/(png|jpeg|gif|webp|bmp|avif)|audio/.*|video/.*|application/pdf|text/plain"), true);
    }

    // Prevent an import from creating a new reference while the same original is being deleted.
    private record Target(String id, String bucket, String path) {}
    private final Set<Target> busy = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private <T> T exclusive(Target target, java.util.function.Supplier<T> operation) {
        if (!busy.add(target)) throw ApiException.conflict("File operation in progress");
        try { return operation.get(); }
        finally { busy.remove(target); }
    }

    @Value("${restfs.upload.max-size:10737418240}")
    private long maxSize;

    @PutMapping
    ResponseEntity<Void> upload(@PathVariable String id, @RequestParam String bucket, @RequestParam String name,
                @RequestParam(defaultValue = "") String path, @RequestParam(defaultValue = "false") boolean parents,
                @RequestParam(defaultValue = "false") boolean replace,
                @RequestParam(required = false) Long offset, @RequestParam(required = false) Long total,
                @RequestParam(required = false) String checksum, HttpServletRequest request) throws IOException {
        registry.bucket(id, bucket);
        var dest = new StorageBrowser.Destination(bucket, path, name, parents, replace);
        long size = request.getContentLengthLong();
        if (size < 0) throw ApiException.invalid("Content-Length required");
        long length = total == null ? size : total;
        if ((offset == null) != (total == null)) throw ApiException.invalid("Missing part parameters");
        if (length > maxSize || size > maxSize) throw new ApiException(ErrorCode.UPLOAD_LIMIT, "Upload exceeds configured limit");
        String type = MediaTypeFactory.getMediaType(name).map(Object::toString).orElse("application/octet-stream");
        var storage = registry.require(id);
        try (var data = request.getInputStream()) {
            return exclusive(new Target(id, bucket, dest.path()), () -> {
                if (reserved(id, bucket, dest.path())) throw ApiException.conflict("Managed file is protected");
                java.util.function.Consumer<java.io.InputStream> publish = in -> {
                    if (replace) requireUnreferenced(id, bucket, dest.path());
                    if (!storage.createFile(dest, in, length, type)) throw ApiException.conflict("File already exists");
                };
                if (offset == null) publish.accept(data);
                else {
                    long next = chunks.append(id, bucket, dest.path(), checksum, offset, size, length, data, publish);
                    if (next < length) return ResponseEntity.accepted().header("Upload-Offset", Long.toString(next)).build();
                }
                return ResponseEntity.status(201).build();
            });
        }
    }

    private void requireUnreferenced(String id, String bucket, String path) {
        if (files.exists(Wrappers.lambdaQuery(FileObject.class)
                .eq(FileObject::getStorageId, id).eq(FileObject::getBucketName, bucket)
                .eq(FileObject::getExternalPath, path)))
            throw ApiException.conflict("File is referenced. Remove the reference in Files first");
    }

    @PostMapping("/change")
    void change(@PathVariable String id, @RequestBody StorageBrowser.Change input) {
        registry.bucket(id, input.bucket());
        var storage = registry.require(id);
        exclusive(new Target(id, input.bucket(), input.source()), () -> {
            protect(id, storage, input, input.source());
            if (input.action() == StorageBrowser.Action.RENAME) protect(id, storage, input, input.target());
            storage.change(input);
            return null;
        });
    }

    private void protect(String id, StorageProvider storage, StorageBrowser.Change input, String path) {
        if (reserved(id, input.bucket(), path)) throw ApiException.conflict("Managed file is protected");
        if (input.action() == StorageBrowser.Action.MKDIR) return;
        requireUnreferenced(id, input.bucket(), path);
        if (!input.directory() && storage.type() != StorageType.WEBDAV) return;
        // Keep physical object directories and imported paths stable.
        if (storage.type() == StorageType.WEBDAV && path.equalsIgnoreCase(input.bucket())
                || (storage.type() == StorageType.LOCAL || storage.type() == StorageType.SFTP)
                && path.matches("(?i)[0-9a-f]{2}(/[0-9a-f]{2})?"))
            throw ApiException.conflict("Managed directory is protected");
        if (files.exists(Wrappers.lambdaQuery(FileObject.class)
                .eq(FileObject::getStorageId,id).eq(FileObject::getBucketName,input.bucket())
                .likeRight(FileObject::getExternalPath,path + "/")))
            throw ApiException.conflict("Folder contains referenced files");
    }

    @DeleteMapping
    void deleteExternal(@PathVariable String id, @RequestParam String bucket, @RequestParam String path,
                        @RequestParam long size, @RequestParam(required = false) String cursor) {
        StorageBrowser.validate(path);
        registry.bucket(id, bucket);
        var storage = registry.require(id);
        int slash = path.lastIndexOf('/');
        String parent = slash < 0 ? "" : path.substring(0, slash);
        String name = path.substring(slash + 1);
        if (reserved(id, bucket, path))
            throw ApiException.conflict("Reserved object. Delete managed files by file ID");
        // Recheck the listing: a WebDAV DELETE on a collection can recursively remove its contents.
        var matches = storage.browse(bucket, parent, cursor, 100, true).items().stream()
                .filter(item -> item.name().equals(name)).toList();
        if (matches.size() != 1 || matches.getFirst().directory() || matches.getFirst().size() != size)
            throw ApiException.conflict("File changed or unavailable. Refresh the directory");
        exclusive(new Target(id, bucket, path), () -> {
            requireUnreferenced(id, bucket, path);
            storage.delete(new ObjectKey(bucket, DigestUtils.sha256Hex(path), path));
            return null;
        });
    }

    record Reference(String appId, String bucket, String path) {}

    @PostMapping("/import")
    Map<String,String> link(@PathVariable String id, @RequestBody Reference ref) {
        if (ref.appId == null || ref.bucket == null) throw ApiException.invalid("Application and bucket required");
        var app = new Access(apps.requireActive(ref.appId), null);
        app.permit(AppRegistry.Permission.UPLOAD);
        app.permit(AppRegistry.Permission.READ);
        app.backend(id, ref.bucket);
        return exclusive(new Target(id, ref.bucket, ref.path), () -> importFile(id, ref, app));
    }

    private Map<String,String> importFile(String id, Reference ref, Access app) {
        var file = describe(id, ref.bucket, ref.path);
        if (file.getOriginalName().length() > 512 || reserved(id, ref.bucket, ref.path))
            throw ApiException.invalid("Cannot reference reserved object names");
        app.upload(Access.Mode.SIMPLE, id, ref.bucket, file.getFileSize(), file.getContentType(), FileVisibility.PRIVATE);
        file.setAppId(ref.appId);
        try {
            files.insert(file);
        } catch (DuplicateKeyException duplicate) {
            throw ApiException.conflict("File already imported");
        }
        return Map.of("fileId", file.getFileId());
    }
}
