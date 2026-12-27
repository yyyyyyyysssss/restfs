package io.restfs.upload;

import com.baomidou.mybatisplus.annotation.DbType;
import io.restfs.auth.Access;
import io.restfs.file.FileVisibility;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import io.restfs.file.FileObject;
import io.restfs.file.FileMetadata;
import io.restfs.file.FileService;
import io.restfs.file.FileStatus;
import io.restfs.file.ChecksumAlgorithm;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.restfs.storage.*;
import io.micrometer.core.instrument.MeterRegistry;
import io.restfs.support.SecureRandomUtils;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.servlet.autoconfigure.MultipartProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import static io.restfs.upload.UploadStatus.*;

@Service
@RequiredArgsConstructor
public class UploadService {
    // SQLite obtains the writer lock at BEGIN IMMEDIATE instead of SELECT FOR UPDATE.
    @Value("${restfs.db.type:mysql}")
    private DbType dbType;

    private final UploadSessionMapper sessions;
    private final UploadPartMapper parts;
    private final StorageRegistry registry;
    private final ObservationRegistry observations;
    private final MeterRegistry meters;
    private final Buckets buckets;
    private final FileService files;
    private final TransactionTemplate tx;
    private final UploadGrantMapper grants;
    private final io.restfs.support.ResourcePolicies policies;

    // Only delegated creation consumes a grant. Never touch this table on a part request.
    private <T> T create(String hash, java.util.function.Supplier<T> insert) {
        var expiry = Access.current().grantExpiry();
        var id = Access.current().appId();
        return tx.execute(status -> {
            policies.lockApp(id);
            if (expiry != null && !expiry.isAfter(java.time.Instant.now())) throw new ApiException(ErrorCode.UNAUTHENTICATED, "Expired grant");
            if (expiry != null) grants.insert(new UploadGrant(hash, LocalDateTime.ofInstant(expiry, ZoneOffset.UTC)));
            T result = insert.get();
            policies.checkQuota(id);
            return result;
        });
    }
    private final MultipartProperties multipart;
    private final MergeExecutor merges;
    private static final int MAX_PARTS = 10_000;
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");

    public record Backend(String space, int minPartSize, long uploadRateLimit, int maxParallelUploads) {}
    public record Capabilities(String defaultSpace, FileVisibility defaultVisibility, long maxFileSize, long maxSimpleUploadSize, long maxPartSize, int maxParts,
                               List<String> checksumAlgorithms, List<Backend> spaces) {}

    private long partLimit() {
        long servletLimit = multipart.getMaxFileSize().toBytes();
        return servletLimit < 0 ? maxPartSize : Math.min(servletLimit, maxPartSize);
    }

    public Capabilities capabilities() {
        var access = Access.current();
        var routes = access.spaces(registry.ids());
        return new Capabilities(routes.defaultSpace(), Access.current().defaultVisibility(), maxSize, Math.min(maxSize, partLimit()), partLimit(), MAX_PARTS,
                List.of(ChecksumAlgorithm.SHA256.algorithm()), routes.spaces().stream()
                .map(t -> {
                    var storage = access.storageFor(t);
                    var hint = policies.uploadHint(access.appId(), storage);
                    return new Backend(t, registry.require(storage).minimumPartSize(),
                            hint.uploadRateLimit(), hint.maxParallelUploads());
                }).toList());
    }

    private static String keyHash(String key) {
        if (key == null) return Access.current().requestKey(null);
        if (key.isBlank() || key.length() > 128 || key.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw ApiException.invalid("Invalid Idempotency-Key");
        }
        return Access.current().requestKey(key);
    }

    private static ApiException keyConflict() {
        return new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "Idempotency-Key reused for a different request");
    }

    private static void verify(String expected, String actual) {
        if (expected != null && !expected.equals(actual)) {
            throw new ApiException(ErrorCode.CHECKSUM_MISMATCH, "SHA-256 mismatch");
        }
    }

    @Value("${restfs.upload.expiration:24h}")
    private Duration expiration;
    @Value("${restfs.upload.lease:15m}")
    private Duration lease;
    @Value("${restfs.upload.max-size:10737418240}")
    private long maxSize;
    @Value("${restfs.upload.max-part-size:20971520}")
    private int maxPartSize;
    @Value("${restfs.upload.max-merge-attempts:5}")
    private int maxMergeAttempts;

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    public UploadSession start(UploadRequest request) {
        return start(request, null);
    }

    private UploadSession previous(UploadSession task) {
        var saved = sessions.selectOne(Wrappers.lambdaQuery(UploadSession.class)
                .eq(UploadSession::getRequestKey, task.getRequestKey()));
        if (saved == null) return null;
        if (!Objects.equals(saved.getSpaceCode(), task.getSpaceCode()) || !Objects.equals(saved.getSubject(), task.getSubject()) || !saved.getAppId().equals(task.getAppId())
                || saved.getVisibility() != task.getVisibility() || !saved.getOriginalName().equals(task.getOriginalName())
                || !saved.getContentType().equals(task.getContentType())
                || !saved.getTotalSize().equals(task.getTotalSize())
                || !saved.getPartSize().equals(task.getPartSize())
                || !saved.getStorageId().equals(task.getStorageId())
                || !saved.getBucketName().equals(task.getBucketName())
                || !Objects.equals(saved.getExpectedChecksum(), task.getExpectedChecksum())) throw keyConflict();
        var authorized = require(saved);
        var storage = registry.require(saved.getStorageId());
        if (storage.type().multipartStrategy() == MultipartStrategy.POSITIONAL && saved.getStatus() == PENDING)
            return preparePositional(saved, storage);
        return authorized;
    }

    public UploadSession start(UploadRequest request, String requestKey) {
        String name = request.filename();
        String type = validate(name, request.contentType());
        long size = request.totalSize();
        int partSize = request.partSize();
        if (request.checksum() != null && !SHA256.matcher(request.checksum()).matches()) {
            throw ApiException.invalid("Invalid SHA-256");
        }
        if (size <= 0 || partSize <= 0) throw ApiException.invalid("Invalid upload size");
        long count = 1 + (size - 1) / partSize;
        if (size > maxSize || partSize > partLimit() || count > MAX_PARTS) {
            throw new ApiException(ErrorCode.UPLOAD_LIMIT, "Upload exceeds configured limits");
        }
        Access.current().select(request.space());
        String storageId = registry.resolve(request.storageId());
        var storage = registry.require(storageId);
        if (count > 1 && partSize < storage.minimumPartSize()) {
            throw ApiException.invalid("Part size below storage minimum: " + storage.minimumPartSize());
        }

        var task = new UploadSession();
        task.setUploadId(SecureRandomUtils.newId());
        task.setObjectKey(ObjectKey.generate(name, type));
        task.setBucketName(registry.bucket(storageId, request.bucket()));
        task.setStorageId(storageId);
        task.setOriginalName(name);
        task.setContentType(type);
        task.setPartSize(partSize);
        task.setTotalSize(size);
        task.setTotalParts((int) count);
        task.setUploadedBytes(0L);
        task.setUploadedParts(0);
        task.setStatus(PENDING);
        task.setMergeAttempts(0);
        task.setCreatedAt(now());
        task.setUpdatedAt(now());
        task.setExpiresAt(now().plus(expiration));
        task.setExpectedChecksum(request.checksum());
        var access = Access.current();
        task.setAppId(access.appId());
        task.setSpaceCode(access.spaceCode());
        task.setSubject(access.subject());
        task.setVisibility(request.visibility() == null ? Access.current().defaultVisibility() : request.visibility());
        access.upload(Access.Mode.MULTIPART, storageId, task.getBucketName(), size, type, task.getVisibility());
        io.restfs.support.Traffic.initiate(storageId);
        task.setRequestKey(keyHash(requestKey));
        if (task.getRequestKey() != null) {
            var saved = previous(task);
            if (saved != null) return saved;
        }
        // SMB has a deterministic backend ID. Persist ownership before creating anything on the NAS.
        boolean positional = storage.type().multipartStrategy() == MultipartStrategy.POSITIONAL;
        task.setStorageUploadId(positional ? task.getObjectKey() : storage.initiate(task.location(), type));
        try {
            create(task.getRequestKey(), () -> sessions.insert(task));
        } catch (RuntimeException ex) {
            try {
                if (!positional) storage.abort(task.location(), task.getStorageUploadId());
            } catch (RuntimeException cleanup) {
                ex.addSuppressed(cleanup);
            }
            if (task.getRequestKey() != null && ex instanceof DuplicateKeyException) {
                var saved = previous(task);
                if (saved != null) return saved;
                throw keyConflict();
            }
            throw ex;
        }
        var created = positional ? preparePositional(task, storage) : task;
        if (created.getStatus() == PENDING) remember(created);
        return created;
    }

    private UploadSession preparePositional(UploadSession task, StorageProvider storage) {
        storage.initiate(task.location(), task.getContentType());
        // A duplicate start can arrive at the NAS after cancellation or publication.
        var current = sessions.selectById(task.getId());
        if (current == null || switch (current.getStatus()) {
            case PENDING, UPLOADING, FAILED -> false;
            case MERGING, RECOVERING -> storage.stat(task.location()).isPresent();
            default -> true;
        }) storage.abort(task.location(), task.getStorageUploadId());
        if (current == null) throw ApiException.missing("Upload");
        return require(current);
    }

    private String validate(String name, String type) {
        if (name == null || name.isBlank() || name.length() > 512 || name.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.invalid("Invalid filename");
        }
        if (type == null || type.isBlank()) type = MediaType.APPLICATION_OCTET_STREAM_VALUE;
        try {
            if (type.length() > 255 || type.chars().anyMatch(Character::isISOControl)
                    || !MediaType.parseMediaType(type).isConcrete()) throw ApiException.invalid("Invalid content type");
        } catch (IllegalArgumentException ex) {
            throw ApiException.invalid("Invalid content type");
        }

        return type;
    }

    /** A single file row protects the temporary and final keys across process failures. */
    public FileObject simple(MultipartFile file, String bucket, String storageId) {
        return simple(file, bucket, storageId, null, null);
    }

    private static InputStream open(MultipartFile data) {
        try {
            return data.getInputStream();
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    private static String digest(MultipartFile data) {
        try (var in = new BufferedInputStream(data.getInputStream(), 65536)) {
            return DigestUtils.sha256Hex(in);
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    public FileObject simple(MultipartFile file, String bucket, String storageId, String requestKey, String expected) {
        return simple(file, bucket, storageId, requestKey, expected, FileVisibility.PRIVATE);
    }

    public FileObject simple(MultipartFile file, String bucket, String storageId, String requestKey,
                             String expected, FileVisibility visibility) {
        String hash = keyHash(requestKey);
        if (expected != null && !SHA256.matcher(expected).matches()) throw ApiException.invalid("Invalid SHA-256");
        String name = file.getOriginalFilename();
        String type = validate(name, file.getContentType());
        long size = file.getSize();
        if (size < 0) throw ApiException.invalid("Invalid upload size");
        if (size > partLimit() || size > maxSize) {
            throw new ApiException(ErrorCode.UPLOAD_LIMIT, "Upload exceeds configured limits");
        }
        storageId = registry.resolve(storageId);
        var storage = registry.require(storageId);
        final String destination = storageId;
        io.restfs.support.Traffic.destination(storageId, size);
        var key = new ObjectKey(registry.bucket(storageId, bucket), ObjectKey.generate(name, type), null, Access.current().appId());
        var access = Access.current();
        access.upload(Access.Mode.SIMPLE, storageId, key.bucket(), size, type, visibility);
        FileObject pending;
        try {
            pending = create(hash, () -> files.begin(destination, key, name, type, size, hash, visibility));
        } catch (DuplicateKeyException duplicate) {
            if (hash == null) throw duplicate;
            var saved = files.byRequestKey(hash);
            if (saved == null || !access.appId().equals(saved.getAppId()) || !access.spaceCode().equals(saved.getSpaceCode()) || saved.getVisibility() != visibility
                    || !Objects.equals(saved.getSubject(), access.subject())) throw keyConflict();
            if (!saved.getStorageId().equals(storageId) || !saved.getBucketName().equals(key.bucket())
                    || !saved.getOriginalName().equals(name) || !saved.getContentType().equals(type)
                    || saved.getFileSize() != size) throw keyConflict();
            if (saved.getStatus() != FileStatus.READY) {
                throw new ApiException(ErrorCode.UPLOAD_IN_PROGRESS, "Upload not ready");
            }
            // Only replay reads the body locally. Never trust a caller-supplied hash as proof of equality.
            if (!digest(file).equals(saved.getChecksum())) throw keyConflict();
            verify(expected, saved.getChecksum());
            return saved;
        }
        FileObject published;
        try {
            var source = new UploadSource(file);
            String etag = Observation.createNotStarted("restfs.storage.upload", observations)
                    .lowCardinalityKeyValue("storage", storageId)
                    .observe(() -> storage.upload(key, type, source, size));
            var checksum = source.checksum();
            verify(expected, checksum);
            published = files.publish(pending, etag, checksum);
        } catch (RuntimeException ex) {
            try {
                files.discard(pending);
            } catch (RuntimeException cleanup) {
                ex.addSuppressed(cleanup);
            }
            throw ex;
        }
        meters.counter("restfs.upload.bytes", "storage", storageId).increment(size);
        return published;
    }

    private UploadSession require(UploadSession task) {
        if (task == null) throw ApiException.missing("Upload");
        Access.current().session(task);
        if (!registry.ids().contains(task.getStorageId()) || !buckets.names().contains(task.getBucketName())) {
            throw ApiException.conflict("Upload belongs to a different storage backend");
        }
        return task;
    }

    private UploadSession lookup(String uploadId, boolean forUpdate) {
        if (uploadId.length() != 22) throw ApiException.missing("Upload");
        return require(sessions.selectOne(Wrappers.lambdaQuery(UploadSession.class)
                .eq(UploadSession::getUploadId, uploadId).last(forUpdate && dbType != DbType.SQLITE, "FOR UPDATE")));
    }

    private void save(UploadSession task) {
        task.setUpdatedAt(now());
        sessions.updateById(task);
    }

    private List<UploadPart> ready(Long taskId) {
        return parts.selectList(Wrappers.lambdaQuery(UploadPart.class)
                .select(UploadPart::getPartNumber, UploadPart::getEtag, UploadPart::getPartSize, UploadPart::getChecksum)
                .eq(UploadPart::getTaskId, taskId).eq(UploadPart::getStatus, PartStatus.READY)
                .orderByAsc(UploadPart::getPartNumber));
    }


    public record Progress(String uploadId, String space, UploadStatus status, int totalParts,
                           long totalSize, long uploadedBytes, List<Integer> uploadedParts, FileMetadata file, Instant expiresAt,
                           int partSize, String filename, String contentType, String checksum, ErrorCode errorCode) {
        @com.fasterxml.jackson.annotation.JsonProperty("fileId")
        public String fileId() {
            return file == null ? null : file.id();
        }
    }

    public Progress progress(String id) {
        return tx.execute(status -> snapshot(lookup(id, false)));
    }

    public Progress progress(UploadSession created) {
        return created.getStatus() == PENDING ? snapshot(created) : progress(created.getUploadId());
    }

    private Progress snapshot(UploadSession task) {
        List<Integer> numbers = task.getUploadedParts() == 0 ? List.of()
                : parts.numbers(task.getId(), PartStatus.READY);
        ErrorCode error = switch (task.getStatus()) {
            case FAILED, RECOVERING -> ErrorCode.CHECKSUM_MISMATCH.name().equals(task.getErrorMessage())
                    ? ErrorCode.CHECKSUM_MISMATCH : ErrorCode.BACKEND_UNAVAILABLE;
            default -> null;
        };
        return new Progress(task.getUploadId(), task.getSpaceCode(), task.getStatus(),
                task.getTotalParts(), task.getTotalSize(), task.getUploadedBytes(), numbers,
                files.findReadyByObjectId(task.getFileObjectId()).map(file -> FileMetadata.from(file, files)).orElse(null),
                task.getExpiresAt().toInstant(ZoneOffset.UTC), task.getPartSize(), task.getOriginalName(),
                task.getContentType(), task.getExpectedChecksum(), error);
    }

    public record Receipt(int partNumber, String checksum, String etag) {
    }

    // Cache immutable routing only. Validity, ownership of the lease and progress always live in SQL.
    private record Plan(long taskId, String storage, ObjectKey key, String backendId,
                        int partSize, int totalParts, long size, String appId, String subject,
                        String requestKey, String spaceCode, String contentType, FileVisibility visibility) {
        void checkSize(int number, long length) {
            if (number < 1 || number > totalParts || length != Math.min(partSize, size - (number - 1L) * partSize)) {
                throw ApiException.invalid("Invalid part number or length");
            }
        }
    }

    private final Map<String, Plan> plans = Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Plan> eldest) {
            return size() > 4096;
        }
    });

    private Plan remember(UploadSession task) {
        var plan = new Plan(task.getId(), task.getStorageId(), task.location(), task.getStorageUploadId(),
                task.getPartSize(), task.getTotalParts(), task.getTotalSize(), task.getAppId(),
                task.getSubject(), task.getRequestKey(), task.getSpaceCode(), task.getContentType(), task.getVisibility());
        plans.put(task.getUploadId(), plan);
        return plan;
    }

    private UploadPart reserve(String id, Plan plan, int number, long length, String checksum) {
        var part = new UploadPart();
        part.setTaskId(plan.taskId());
        part.setPartNumber(number);
        part.setPartSize(length);
        part.setChecksum(checksum);
        part.setCreatedAt(now());
        part.setStatus(PartStatus.WRITING);
        part.setLeaseId(SecureRandomUtils.newId());
        part.setLeaseUntil(now().plus(lease));
        part.setUpdatedAt(part.getCreatedAt());
        try {
            if (parts.reserve(id, part, PENDING, UPLOADING) == 1) return part;
        } catch (DuplicateKeyException duplicate) {
            // Retry reads the previous receipt under the session lock.
        }
        return tx.execute(status -> retry(id, part));
    }

    private UploadPart retry(String id, UploadPart part) {
        var task = lookup(id, true);
        boolean writable = (task.getStatus() == PENDING || task.getStatus() == UPLOADING)
                && task.getExpiresAt().isAfter(now());
        if (!writable && task.getStatus() != COMPLETED && task.getStatus() != MERGING
                && task.getStatus() != RECOVERING) throw ApiException.conflict("Upload is no longer writable");
        var saved = parts.selectOne(Wrappers.lambdaQuery(UploadPart.class)
                .eq(UploadPart::getTaskId, task.getId()).eq(UploadPart::getPartNumber, part.getPartNumber()));
        if (saved == null || !part.getChecksum().equals(saved.getChecksum())) {
            throw ApiException.conflict("Part number already reserved for different content");
        }
        if (saved.getStatus() == PartStatus.READY) return saved;
        if (!writable) throw ApiException.conflict("Upload is no longer writable");
        if (saved.getLeaseUntil().isAfter(now()))
            throw new ApiException(ErrorCode.PART_WRITE_IN_PROGRESS, "Part is being written");
        part.setId(saved.getId());
        part.setCreatedAt(saved.getCreatedAt());
        part.setLeaseUntil(now().plus(lease));
        parts.updateById(part);
        return part;
    }

    private static LambdaUpdateWrapper<UploadPart> owned(UploadPart part) {
        return Wrappers.lambdaUpdate(UploadPart.class)
                .eq(UploadPart::getTaskId, part.getTaskId()).eq(UploadPart::getPartNumber, part.getPartNumber())
                .eq(UploadPart::getStatus, PartStatus.WRITING).eq(UploadPart::getLeaseId, part.getLeaseId());
    }

    private boolean commitPart(UploadPart part, String etag) {
        var time = now();
        var expires = time.plus(expiration);
        long taskId = part.getTaskId();
        long size = part.getPartSize();
        boolean last = sessions.advance(taskId, size, time, expires, PENDING, UPLOADING) == 0;
        if (last && sessions.finish(taskId, size, time, expires, PENDING, UPLOADING) != 1) {
            throw ApiException.conflict("Upload is no longer writable");
        }
        int changed = parts.update(owned(part).set(UploadPart::getEtag, etag)
                .set(UploadPart::getStatus, PartStatus.READY).set(UploadPart::getUpdatedAt, time)
                .set(UploadPart::getLeaseUntil, null));
        if (changed != 1) throw ApiException.conflict("Part lease lost");
        return last;
    }

    public Receipt write(String id, int number, MultipartFile data) {
        return write(id, number, data, null, false);
    }

    public Receipt writeAsync(String id, int number, MultipartFile data, String expected) {
        return write(id, number, data, expected, true);
    }

    private Plan authorizedPlan(String id) {
        var plan = plans.get(id);
        if (plan == null) return remember(lookup(id, false));
        Access.current().session(id, plan.appId(), plan.subject(), plan.requestKey(), plan.spaceCode(),
                plan.size(), plan.contentType(), plan.visibility());
        return plan;
    }

    public String partStorage(String id) {
        return authorizedPlan(id).storage();
    }

    private Receipt write(String id, int number, MultipartFile data, String expected, boolean background) {
        if (id.length() != 22) throw ApiException.missing("Upload");
        if (number < 1 || number > MAX_PARTS || data.getSize() > partLimit()) {
            throw ApiException.invalid("Invalid part number or length");
        }
        var plan = authorizedPlan(id);
        plan.checkSize(number, data.getSize());
        io.restfs.support.Traffic.destination(plan.storage(), data.getSize());
        if (expected != null && !SHA256.matcher(expected).matches()) throw ApiException.invalid("Invalid part SHA-256");
        String checksum = expected == null ? digest(data) : expected;
        var part = reserve(id, plan, number, data.getSize(), checksum);
        if (part.getStatus() == PartStatus.READY) {
            if (expected != null) verify(expected, digest(data));
            return new Receipt(number, checksum, part.getEtag());
        }
        boolean last = Observation.createNotStarted("restfs.upload.part", observations)
                .lowCardinalityKeyValue("storage", plan.storage())
                .observe(() -> storePart(plan, part, data, expected));
        meters.counter("restfs.upload.bytes", "storage", plan.storage()).increment(data.getSize());
        if (last) {
            if (background) merges.submit(id, () -> complete(id));
            else complete(id);
        }
        return new Receipt(number, checksum, part.getEtag());
    }

    private boolean storePart(Plan plan, UploadPart part, MultipartFile data, String expected) {
        try {
            var storage = registry.require(plan.storage());
            // Even a writer that lost its lease may overlap a retry. Verify before touching shared bytes.
            boolean positional = storage.type().multipartStrategy() == MultipartStrategy.POSITIONAL;
            if (positional && expected != null) verify(expected, digest(data));
            var source = expected == null || positional ? null : new UploadSource(data);
            int number = part.getPartNumber();
            long offset = (number - 1L) * plan.partSize();
            String etag = storage.writePart(plan.key(), plan.backendId(), number, offset,
                    source != null ? source : () -> open(data), data.getSize());
            if (source != null) verify(expected, source.checksum());
            part.setEtag(etag);
            return Boolean.TRUE.equals(tx.execute(status -> commitPart(part, etag)));
        } catch (RuntimeException failure) {
            // Also covers transaction rollback and unknown commit outcomes. Never release another writer.
            try {
                parts.update(owned(part).set(UploadPart::getLeaseUntil, now()));
            } catch (RuntimeException release) {
                failure.addSuppressed(release);
            }
            throw failure;
        }
    }

    private UploadSession claimMerge(String id) {
        var task = lookup(id, true);
        if (task.getStatus() == COMPLETED) return task;
        if (task.getStatus() == FAILED && ErrorCode.CHECKSUM_MISMATCH.name().equals(task.getErrorMessage())) {
            throw new ApiException(ErrorCode.CHECKSUM_MISMATCH, "SHA-256 mismatch");
        }
        boolean retry = task.getStatus() == MERGING || task.getStatus() == RECOVERING;
        if (retry && task.getLeaseUntil().isAfter(now())) throw ApiException.conflict("Merge in progress");
        if (!retry && task.getStatus() != UPLOADING) {
            throw ApiException.conflict("Upload is not active");
        }
        if (!task.getUploadedParts().equals(task.getTotalParts())
                || !task.getUploadedBytes().equals(task.getTotalSize())) {
            throw ApiException.conflict("Upload is incomplete");
        }
        task.setStatus(retry ? RECOVERING : MERGING);
        task.setLeaseId(SecureRandomUtils.newId());
        task.setLeaseUntil(now().plus(lease));
        task.setMergeAttempts(task.getMergeAttempts() + 1);
        task.setMergeStartedAt(now());
        save(task);
        return task;
    }

    public FileObject complete(String id) {
        var task = tx.execute(status -> claimMerge(id));
        if (task.getStatus() == COMPLETED) return files.getByObjectId(task.getFileObjectId());
        return Observation.createNotStarted("restfs.upload.merge", observations)
                .lowCardinalityKeyValue("storage", task.getStorageId())
                .observe(() -> merge(task));
    }

    static String verifyPositional(InputStream input, List<UploadPart> records) throws IOException {
        var whole = DigestUtils.getSha256Digest();
        var part = DigestUtils.getSha256Digest();
        byte[] buffer = new byte[256 * 1024];
        int expected = 1;
        for (var receipt : records) {
            if (receipt.getPartNumber() != expected++ || receipt.getChecksum() == null)
                throw new StorageException("Missing part receipt");
            long remaining = receipt.getPartSize();
            while (remaining > 0) {
                int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (count <= 0) throw new EOFException("Incomplete SMB part");
                part.update(buffer, 0, count);
                whole.update(buffer, 0, count);
                remaining -= count;
            }
            verify(receipt.getChecksum(), HexFormat.of().formatHex(part.digest()));
        }
        return HexFormat.of().formatHex(whole.digest());
    }

    private FileObject merge(UploadSession task) {
        String id = task.getUploadId();
        var storage = registry.require(task.getStorageId());
        ObjectKey key = task.location();
        var heartbeat = merges.heartbeat(id, lease, () -> sessions.update(Wrappers.lambdaUpdate(UploadSession.class)
                .eq(UploadSession::getId, task.getId()).eq(UploadSession::getLeaseId, task.getLeaseId())
                .in(UploadSession::getStatus, MERGING, RECOVERING).set(UploadSession::getLeaseUntil, now().plus(lease))));
        try {
            var records = ready(task.getId());
            if (records.size() != task.getTotalParts()) throw ApiException.conflict("Missing parts");
            // A previous attempt may have published the object before the DB commit.
            var existing = task.getStatus() == RECOVERING ? storage.stat(key) : Optional.<StorageProvider.Metadata>empty();
            // Interrupted sequential writes can leave a partial object. Replay from the staged parts.
            if (storage.type().multipartStrategy() == MultipartStrategy.FILESYSTEM) {
                existing = existing.filter(object -> object.size() == task.getTotalSize());
            }
            String checksum = records.size() == 1 ? records.getFirst().getChecksum() : null;
            if (existing.isEmpty()) {
                var ordered = records.stream().map(p ->
                        new StorageProvider.Part(p.getPartNumber(), p.getEtag(), p.getPartSize())).toList();
                checksum = storage.complete(key, task.getStorageUploadId(), ordered, task.getContentType()).orElse(checksum);
            }
            var metadata = existing.or(() -> storage.stat(key))
                    .orElseThrow(() -> new StorageException("Object not visible"));
            if (metadata.size() != task.getTotalSize()) throw new StorageException("Final size mismatch");
            if (storage.type().multipartStrategy() == MultipartStrategy.POSITIONAL) {
                // Validate each persisted receipt, including after rename succeeded but SQL commit failed.
                try (var input = storage.openSequential(key, task.getTotalSize())) {
                    checksum = verifyPositional(input, records);
                } catch (IOException failure) { throw new StorageException(failure); }
            } else if (task.getExpectedChecksum() != null && checksum == null) {
                var digest = DigestUtils.getSha256Digest();
                try (var in = new java.security.DigestInputStream(storage.openSequential(key, task.getTotalSize()), digest)) {
                    if (in.transferTo(OutputStream.nullOutputStream()) != task.getTotalSize()) {
                        throw new EOFException("Incomplete checksum read");
                    }
                    checksum = HexFormat.of().formatHex(digest.digest());
                } catch (IOException ex) {
                    throw new StorageException(ex);
                }
            }
            verify(task.getExpectedChecksum(), checksum);
            String finalChecksum = checksum;
            storage.afterComplete(key, task.getStorageUploadId());
            return tx.execute(status -> {
                var current = lookup(id, true);
                if (!task.getLeaseId().equals(current.getLeaseId())) throw ApiException.conflict("Merge lease lost");
                var file = files.register(current, metadata.etag(), finalChecksum);
                current.setStatus(COMPLETED);
                current.setFileObjectId(file.getId());
                current.setCompletedAt(now());
                current.setErrorMessage(null);
                current.setLeaseUntil(null);
                current.setLeaseId(null);
                save(current);
                return file;
            });
        } catch (RuntimeException ex) {
            boolean mismatch = ex instanceof ApiException api && api.getCode() == ErrorCode.CHECKSUM_MISMATCH;
            // If even this update fails, the existing lease still bounds recovery time.
            sessions.update(Wrappers.lambdaUpdate(UploadSession.class)
                    .eq(UploadSession::getId, task.getId()).eq(UploadSession::getLeaseId, task.getLeaseId())
                    .in(UploadSession::getStatus, MERGING, RECOVERING)
                    .set(UploadSession::getStatus, mismatch || task.getMergeAttempts() >= maxMergeAttempts ? FAILED : RECOVERING)
                    .set(UploadSession::getUpdatedAt, now()).set(UploadSession::getLeaseUntil, now())
                    .set(UploadSession::getErrorMessage, mismatch ? ErrorCode.CHECKSUM_MISMATCH.name()
                            : ErrorCode.BACKEND_UNAVAILABLE.name()));
            throw ex;
        } finally {
            heartbeat.cancel(false);
        }
    }

    public void cancel(String id) {
        terminate(id, false);
    }

    void terminate(String id, boolean expired) {
        var task = tx.execute(status -> {
            var current = lookup(id, true);
            var state = current.getStatus();
            if (state == ABORTED || state == EXPIRED) return null;
            if (state == COMPLETED || state == MERGING || state == RECOVERING) {
                throw ApiException.conflict("Cannot cancel merged or merging upload");
            }
            if (expired && state != EXPIRING && current.getExpiresAt().isAfter(now())) return null;
            if (expired && state == UPLOADING && current.getUploadedParts().equals(current.getTotalParts())) return null;
            // Fence late commits before releasing the session lock. Only storage cleanup
            // must wait for active writers, which UploadCleanupJob revisits.
            if (state != ABORTING && state != EXPIRING) {
                current.setStatus(expired ? EXPIRING : ABORTING);
                save(current);
            }
            if (parts.selectCount(Wrappers.lambdaQuery(UploadPart.class)
                    .eq(UploadPart::getTaskId, current.getId()).eq(UploadPart::getStatus, PartStatus.WRITING)
                    .gt(UploadPart::getLeaseUntil, now())) > 0) {
                return null;
            }
            return current;
        });
        if (task == null) return;
        var storage = registry.require(task.getStorageId());
        storage.abort(task.location(), task.getStorageUploadId());
        // A failed merge may have published bytes without a committed file record.
        if (task.getMergeAttempts() > 0) storage.discardUpload(task.location());
        tx.executeWithoutResult(status -> {
            var current = lookup(id, true);
            if (current.getStatus() != ABORTING && current.getStatus() != EXPIRING) return;
            parts.delete(Wrappers.lambdaQuery(UploadPart.class).eq(UploadPart::getTaskId, current.getId()));
            current.setUploadedParts(0);
            current.setUploadedBytes(0L);
            current.setStatus(current.getStatus() == EXPIRING ? EXPIRED : ABORTED);
            save(current);
        });
    }
}
