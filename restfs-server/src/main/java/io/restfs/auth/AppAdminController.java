package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.auth.AppRegistry.Permission;
import io.restfs.auth.AppRegistry.Location;
import io.restfs.storage.StorageRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import io.restfs.file.FileVisibility;
import io.restfs.support.SecureRandomUtils;
import io.restfs.upload.UploadSession;
import io.restfs.upload.UploadSessionMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.commons.codec.digest.DigestUtils;
import java.time.Instant;
import java.util.stream.Collectors;

import static io.restfs.auth.AppRegistry.Permission.*;

@RestController
@RequiredArgsConstructor
class AppAdminController {
    static final String PATH = "/api/v1/admin/apps";
    private final AppRegistry apps;
    private final AppMapper records;
    private final AppStorageMapper bindings;
    private final UploadSessionMapper sessions;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final StorageRegistry storage;

    @Value("${restfs.upload.max-size:10737418240}")
    private long limit;

    record Registration(@NotBlank @Size(max = 128) String appName,
                        @Size(min = 1) Set<@NotNull Permission> permissions,
                        @Size(min = 1, max = 64) List<@NotNull @Valid Location> locations,
                        FileVisibility defaultVisibility,
                        @Positive Long maxSize) {
    }

    @PostMapping(path = PATH, consumes = "application/json", produces = "application/json")
    ResponseEntity<AppRegistry.Credentials> create(@Valid @RequestBody Registration input) {
        return save(null, input, AppRegistry.Status.ACTIVE);
    }

    @PatchMapping(PATH + "/{id}")
    ResponseEntity<AppRegistry.Credentials> update(@PathVariable String id,
            @RequestParam AppRegistry.Status status, @Valid @RequestBody Registration input) {
        return save(id, input, status);
    }

    private ResponseEntity<AppRegistry.Credentials> save(String id, Registration input, AppRegistry.Status status) {
        var permissions = input.permissions() == null ? Set.of(UPLOAD, READ, GRANT, SIGN, CHECK) : input.permissions();
        var locations = input.locations();
        if (locations == null) {
            String defaultId = storage.defaultStorageId();
            String bucket = storage.bucket(defaultId, null);
            locations = List.of(new Location(defaultId, bucket, defaultId + " / " + bucket));
        }
        var unique = new HashSet<List<String>>();
        for (var location : locations) {
            storage.bucket(location.storageId(), location.bucket());
            if (!unique.add(List.of(location.storageId(), location.bucket())))
                throw ApiException.invalid("Duplicate storage location");
        }
        var visibility = Objects.requireNonNullElse(input.defaultVisibility(), FileVisibility.PRIVATE);
        if (visibility == FileVisibility.PUBLIC && !permissions.contains(PUBLIC))
            throw ApiException.invalid("Public uploads require PUBLIC permission");
        long maxSize = input.maxSize() == null ? limit : input.maxSize();
        if (maxSize > limit) throw ApiException.invalid("maxSize exceeds server limit");
        if (permissions.contains(SIGN) && !permissions.contains(READ))
            throw ApiException.invalid("SIGN requires READ");
        if ((permissions.contains(GRANT) || permissions.contains(PUBLIC)) && !permissions.contains(UPLOAD))
            throw ApiException.invalid("GRANT and PUBLIC require UPLOAD");
        var selected = locations;
        if (id != null) {
            tx.executeWithoutResult(transaction -> {
                var update = new App(id, input.appName().strip(), null,
                        permissions.stream().map(Enum::name).sorted().collect(Collectors.joining(",")),
                        visibility, maxSize, status);
                if (records.updateById(update) == 0) throw ApiException.missing("App");
                apps.replaceLocations(id, selected);
            });
            apps.invalidate(id);
            return ResponseEntity.noContent().build();
        }
        var credentials = tx.execute(transaction -> apps.insert(input.appName().strip(), permissions, selected, visibility, maxSize));
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(credentials);
    }

    record Listing(String appId, String appName, String status, List<String> permissions,
                   List<Location> locations, String defaultVisibility, long maxSize) {}

    @GetMapping(PATH)
    List<Listing> list() {
        var locations = new HashMap<String, List<Location>>();
        for (var binding : bindings.listForConsole())
            locations.computeIfAbsent(binding.appId(), key -> new ArrayList<>()).add(binding.location());
        return records.listForConsole().stream().map(row -> new Listing(row.getAppId(), row.getAppName(),
                row.getStatus().name(), List.of(row.getPermissions().split(",")),
                locations.getOrDefault(row.getAppId(), List.of()), row.getDefaultVisibility().name(), row.getMaxSize())).toList();
    }

    @GetMapping(PATH + "/{id}")
    Listing detail(@PathVariable String id) {
        return list().stream().filter(row -> id.equals(row.appId())).findFirst()
                .orElseThrow(() -> ApiException.missing("App"));
    }

    @PostMapping(PATH + "/{id}/reset-secret")
    AppRegistry.Credentials rotate(@PathVariable String id) { return apps.rotate(id); }

    record Request(@NotNull Access.Mode mode, String storageId, String bucket,
                   @PositiveOrZero long size, FileVisibility visibility, @Size(max=128) String grantId,
                   @Pattern(regexp="[A-Za-z0-9_-]{22}") String uploadId) {}

    @PostMapping(PATH + "/{id}/upload-grants")
    Map<String,Object> grant(@PathVariable String id, @Valid @RequestBody Request request) {
        var app = apps.requireActive(id);
        var access = new Access(app, null);
        access.permit(UPLOAD);
        access.permit(GRANT);
        var visibility = request.visibility() == null ? access.defaultVisibility() : request.visibility();
        var type = storage.resolve(request.storageId() == null ? access.defaultStorage(null) : request.storageId());
        var bucket = storage.bucket(type, request.bucket() == null ? access.defaultBucket(type, null) : request.bucket());
        access.upload(request.mode(), type, bucket, request.size(), "", visibility);
        if (request.size() > limit) throw ApiException.invalid("File too large");
        String grantId = request.grantId() == null ? SecureRandomUtils.newId() : request.grantId();
        if (!grantId.matches("[A-Za-z0-9_-]{22}")) throw ApiException.invalid("Invalid grant");
        var claims = new HashMap<String,Object>();
        claims.put("sub", "console");
        claims.put("jti", grantId);
        claims.put("mode", request.mode().name());
        claims.put("bucket", bucket);
        claims.put("storageId", type);
        claims.put("visibility", visibility.name());
        claims.put("maxSize", Math.max(1,request.size()));
        if (request.uploadId() != null) {
            var hash = DigestUtils.sha256Hex("grant " + id + ":" + grantId);
            if (request.mode() != Access.Mode.MULTIPART || !sessions.exists(Wrappers.lambdaQuery(UploadSession.class)
                    .eq(UploadSession::getUploadId, request.uploadId()).eq(UploadSession::getAppId, id)
                    .eq(UploadSession::getSubject, "console").eq(UploadSession::getRequestKey, hash)
                    .eq(UploadSession::getStorageId, type).eq(UploadSession::getBucketName, bucket)
                    .eq(UploadSession::getTotalSize, request.size()).eq(UploadSession::getVisibility, visibility)))
                throw Access.denied();
            claims.put("uploadId",request.uploadId());
        }
        var now = Instant.now();
        var token = AppTokens.sign(id,app.secret(),AppTokens.Type.UPLOAD,now,900,claims);
        claims.put("grantId", grantId);
        claims.put("token", token);
        claims.put("expiresAt", now.plusSeconds(900));
        return claims;
    }
}
