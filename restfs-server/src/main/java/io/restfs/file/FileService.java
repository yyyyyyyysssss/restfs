package io.restfs.file;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.restfs.api.ApiException;
import io.restfs.auth.Access;
import io.restfs.image.Images;
import io.restfs.image.ImageFormat;
import io.restfs.image.ThumbnailSize;
import io.restfs.storage.Buckets;
import io.restfs.storage.ObjectKey;
import io.restfs.storage.StorageRegistry;
import io.restfs.support.SecureRandomUtils;
import io.restfs.upload.UploadSession;
import io.restfs.upload.UploadSessionMapper;
import org.springframework.transaction.support.TransactionTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.HashSet;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class FileService {
    private final FileObjectMapper files;
    private final UploadSessionMapper sessions;
    private final TransactionTemplate tx;
    private final StorageRegistry registry;
    private final Buckets buckets;
    private final ChecksumWorker checksums;

    @Value("${file.access-url}")
    private String publicUrl;

    public String url(String path) {
        return publicUrl.replaceFirst("/+$", "") + "/api/v1/" + path;
    }

    private FileObject byFileId(String fileId) {
        if (fileId.length() != 22) return null;
        return files.selectOne(Wrappers.lambdaQuery(FileObject.class).eq(FileObject::getFileId, fileId));
    }

    public FileObject get(String fileId) {
        return requireReady(byFileId(fileId));
    }

    public FileObject getByObjectId(Long objectId) {
        return findReadyByObjectId(objectId).orElseThrow(() -> ApiException.missing("File"));
    }

    public Optional<FileObject> findReadyByObjectId(Long objectId) {
        return Optional.ofNullable(objectId).map(files::selectById)
                .filter(file -> file.getStatus() == FileStatus.READY).map(this::requireReady);
    }

    private FileObject requireReady(FileObject file) {
        if (file == null || file.getStatus() != FileStatus.READY) throw ApiException.missing("File");
        verifyBackend(file);
        return file;
    }

    private void verifyBackend(FileObject file) {
        Access.current().file(file);
        if (!registry.bucketMap().getOrDefault(file.getStorageId(), java.util.List.of()).contains(file.getBucketName())) {
            throw ApiException.conflict("File belongs to a different storage backend");
        }
    }

    public Optional<FileObject> find(String checksum, long size, String requestedBucket, String requestedType) {
        var storage = registry.resolve(requestedType);
        String bucket = registry.bucket(storage, requestedBucket);
        Access.current().backend(storage, bucket);
        var query = Wrappers.lambdaQuery(FileObject.class)
                .eq(FileObject::getAppId, Access.current().appId())
                .eq(FileObject::getChecksumAlgorithm, ChecksumAlgorithm.SHA256).eq(FileObject::getChecksum, checksum)
                .eq(FileObject::getFileSize, size).eq(FileObject::getStatus, FileStatus.READY)
                .eq(FileObject::getStorageId, storage).eq(FileObject::getBucketName, bucket);
        var file = files.selectOne(query.orderByDesc(FileObject::getCreatedAt).last("LIMIT 1"));
        return Optional.ofNullable(file);
    }

    private FileObject metadata(String storage, ObjectKey key, String name, String type, long size) {
        var file = new FileObject();
        file.setFileId(SecureRandomUtils.newId());
        file.setStorageId(storage);
        file.setBucketName(key.bucket());
        file.setObjectKey(key.key());
        file.setOriginalName(name);
        file.setContentType(type);
        file.setFileSize(size);
        file.setChecksumAlgorithm(ChecksumAlgorithm.SHA256);
        file.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        file.setUpdatedAt(file.getCreatedAt());
        return file;
    }

    public FileObject begin(String storage, ObjectKey key, String name, String type, long size) {
        return begin(storage, key, name, type, size, null);
    }

    public FileObject byRequestKey(String key) {
        return files.selectOne(Wrappers.lambdaQuery(FileObject.class).eq(FileObject::getRequestKey, key));
    }

    public FileObject begin(String storage, ObjectKey key, String name, String type, long size, String requestKey) {
        return begin(storage, key, name, type, size, requestKey, FileVisibility.PRIVATE);
    }

    public FileObject begin(String storage, ObjectKey key, String name, String type, long size,
                            String requestKey, FileVisibility visibility) {
        var file = metadata(storage, key, name, type, size);
        file.setAppId(Access.current().appId());
        file.setSpaceCode(Access.current().spaceCode());
        file.setSubject(Access.current().subject());
        file.setVisibility(visibility);
        file.setRequestKey(requestKey);
        file.setStatus(FileStatus.WRITING);
        file.setEtag(key.key());
        files.insert(file);
        return file;
    }

    public FileObject publish(FileObject file, String etag, String checksum) {
        var now = LocalDateTime.now(ZoneOffset.UTC);
        int changed = files.update(Wrappers.lambdaUpdate(FileObject.class)
                .eq(FileObject::getId, file.getId()).eq(FileObject::getStatus, FileStatus.WRITING)
                .set(FileObject::getEtag, etag).set(FileObject::getChecksum, checksum)
                .set(FileObject::getStatus, FileStatus.READY).set(FileObject::getUpdatedAt, now));
        if (changed != 1) throw ApiException.conflict("Upload expired");
        file.setUpdatedAt(now);
        file.setStatus(FileStatus.READY);
        file.setEtag(etag);
        file.setChecksum(checksum);
        return file;
    }

    // Fence cleanup against a successful publish, including uncertain outcomes after a database timeout.
    public void discard(FileObject file) {
        if (file.getStatus() != FileStatus.DISCARDING) {
            int changed = files.update(Wrappers.lambdaUpdate(FileObject.class)
                    .eq(FileObject::getId, file.getId()).eq(FileObject::getStatus, FileStatus.WRITING)
                    .set(FileObject::getStatus, FileStatus.DISCARDING));
            if (changed == 0 && files.selectById(file.getId()) != null) return;
        }
        registry.require(file.getStorageId()).discardUpload(file.location());
        files.deleteById(file.getId());
    }

    public List<FileObject> abandoned(LocalDateTime cutoff, int limit) {
        var result = new java.util.ArrayList<FileObject>();
        for (var state : new FileStatus[]{FileStatus.DISCARDING, FileStatus.WRITING}) {
            result.addAll(files.selectList(Wrappers.lambdaQuery(FileObject.class)
                    .select(FileObject::getId, FileObject::getFileId, FileObject::getStatus,
                            FileObject::getStorageId, FileObject::getBucketName, FileObject::getAppId, FileObject::getObjectKey)
                    .eq(FileObject::getStatus, state)
                    .le(FileObject::getUpdatedAt, state == FileStatus.WRITING ? cutoff : LocalDateTime.now(ZoneOffset.UTC))
                    .in(FileObject::getStorageId, registry.ids()).in(FileObject::getBucketName, buckets.names())
                    .orderByAsc(FileObject::getUpdatedAt).last("LIMIT " + limit)));
        }
        return result;
    }

    // Inside the same transaction as the multipart session's COMPLETED transition.
    public FileObject register(UploadSession task, String etag, String checksum) {
        var file = metadata(task.getStorageId(), task.location(), task.getOriginalName(),
                task.getContentType(), task.getTotalSize());
        file.setAppId(task.getAppId());
        file.setSpaceCode(task.getSpaceCode());
        file.setSubject(task.getSubject());
        file.setVisibility(task.getVisibility());
        file.setEtag(etag);
        file.setChecksum(checksum);
        if (checksum == null) file.setChecksumDueAt(file.getCreatedAt());
        file.setStatus(FileStatus.READY);
        files.insert(file);
        return file;
    }

    public void delete(String id) {
        var file = byFileId(id);
        if (file == null || (file.getStatus() != FileStatus.READY && file.getStatus() != FileStatus.DELETING)) return;
        verifyBackend(file);
        Access.current().backend(file.getStorageId(), file.getBucketName());
        files.update(Wrappers.lambdaUpdate(FileObject.class).eq(FileObject::getId, file.getId())
                .eq(FileObject::getStatus, FileStatus.READY).set(FileObject::getStatus, FileStatus.DELETING)
                .set(FileObject::getUpdatedAt, LocalDateTime.now(ZoneOffset.UTC)));
        checksums.cancel(id);
        if (file.getExternalPath() != null) {
            files.deleteById(file.getId());
            return;
        }
        var storage = registry.require(file.getStorageId());
        if (Images.candidate(file.getContentType())) {
            var original = file.location();
            var names = new HashSet<String>();
            for (var size : ThumbnailSize.values()) {
                for (var format : ImageFormat.values()) names.add(size.key(original, format).key());
            }
            storage.deleteWithVariants(original, names);
        } else {
            storage.delete(file.location());
        }
        tx.executeWithoutResult(status -> {
            sessions.update(Wrappers.lambdaUpdate(UploadSession.class)
                    .eq(UploadSession::getFileObjectId, file.getId())
                    .set(UploadSession::getFileObjectId, null));
            files.deleteById(file.getId());
        });
    }

    public List<String> pendingDeletes(int limit) {
        return files.selectList(Wrappers.lambdaQuery(FileObject.class).select(FileObject::getFileId)
                .eq(FileObject::getStatus, FileStatus.DELETING)
                .le(FileObject::getUpdatedAt, LocalDateTime.now(ZoneOffset.UTC))
                .in(FileObject::getStorageId, registry.ids()).in(FileObject::getBucketName, buckets.names())
                .orderByAsc(FileObject::getUpdatedAt).last("LIMIT " + limit))
                .stream().map(FileObject::getFileId).toList();
    }
}
