package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import io.restfs.file.FileObject;
import io.restfs.file.FileVisibility;
import io.restfs.upload.UploadSession;
import org.apache.commons.codec.digest.DigestUtils;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

import static io.restfs.auth.AppRegistry.Permission.*;

public final class Access {
    public enum Mode { SIMPLE, MULTIPART }
    record Grant(String key, String subject, Mode mode, String space,
                 long maxSize, String contentType, String uploadId, FileVisibility visibility, Instant expires) {}

    private static final ThreadLocal<Access> CURRENT = new ThreadLocal<>();
    private static final Access INTERNAL = new Access(null, null);
    static final Access ADMIN = new Access(null, null);
    static final Access GUEST = new Access(null, null);
    private final AppRegistry.Principal app;
    private final Grant grant;
    private AppRegistry.Location selected;
    private String downloadId;
    private String downloadScope;
    private Instant downloadExpiry;

    public Instant downloadExpiry() { return downloadExpiry; }

    void download(String id, String scope, Instant expiry) {
        permit(READ);
        permit(SIGN);
        if (id == null || scope == null) throw invalid();
        downloadExpiry = expiry;
        downloadId = id;
        downloadScope = scope;
    }

    public String signedFile(String scope) {
        if (downloadId == null || !("*".equals(downloadScope) || downloadScope.equals(scope)))
            throw new ApiException(ErrorCode.INVALID_SIGNATURE, "Invalid or expired URL");
        return downloadId;
    }

    void checkRoute(Mode mode, boolean create) {
        if (grant != null && (grant.mode() != mode || create && (grant.uploadId() != null || app.writable(grant.space()).isEmpty()))) throw denied();
    }

    Access(AppRegistry.Principal app, Grant grant) {
        this.app = app;
        this.grant = grant;
    }

    static void bind(Access access) { CURRENT.set(access); }
    static void clear() { CURRENT.remove(); }

    // Scheduler and merge workers have no servlet request. Never inherit the triggering caller.
    public static Access current() {
        var access = CURRENT.get();
        return access == null ? INTERNAL : access;
    }

    static ApiException invalid() { return new ApiException(ErrorCode.UNAUTHENTICATED, "Invalid or expired credential"); }
    static ApiException denied() { return new ApiException(ErrorCode.FORBIDDEN, "Access denied"); }

    void permit(AppRegistry.Permission permission) {
        if (app == null || !app.permissions().contains(permission)) throw denied();
    }

    public String appId() { return app == null ? "legacy" : app.id(); }
    public String subject() { return grant == null ? null : grant.subject(); }
    public String spaceCode() {
        if (grant != null) return grant.space();
        return selected == null ? "default" : selected.space();
    }
    public Instant grantExpiry() { return grant == null ? null : grant.expires(); }

    public String requestKey(String key) {
        if (grant != null) return grant.key();
        if (key == null) return null;
        return DigestUtils.sha256Hex(appId().equals("legacy") ? key : "app " + appId() + ":" + key);
    }

    public void select(String space) {
        if (app == null || space == null) return;
        if (grant != null && !space.equals(grant.space())) throw denied();
        selected = app.writable(space).orElseThrow(Access::denied);
    }

    // Resolve only for new writes and lookups. Sessions already carry their destination.
    private AppRegistry.Location destination() {
        return selected != null ? selected : app.writable(spaceCode()).orElseThrow(Access::denied);
    }

    public String defaultStorage(String fallback) {
        return app == null ? fallback : destination().storageId();
    }

    public String defaultBucket(String storage, String fallback) {
        if (app == null) return fallback;
        var route = destination();
        if (!route.storageId().equals(storage)) throw denied();
        return route.bucket();
    }

    public FileVisibility defaultVisibility() {
        if (grant != null) return grant.visibility();
        return app == null ? FileVisibility.PRIVATE : app.visibility();
    }

    public record Spaces(String defaultSpace, java.util.List<String> spaces) {}

    public Spaces spaces(java.util.Set<String> enabled) {
        if (app == null) return new Spaces(null, java.util.List.of());
        var writable = app.locations().stream()
                .filter(l -> grant == null || l.space().equals(grant.space()))
                .toList();
        var names = writable.stream().filter(l -> enabled.contains(l.storageId()))
                .map(AppRegistry.Location::space).toList();
        String primary = names.contains("default") ? "default" : null;
        return new Spaces(primary, names);
    }

    public String storageFor(String space) {
        return app.writable(space).orElseThrow(Access::denied).storageId();
    }

    public void backend(String storage, String bucket) {
        if (this == INTERNAL || this == ADMIN) return;
        if (app == null || !app.allows(storage, bucket)) throw denied();
    }

    public void file(FileObject file) {
        if (this == INTERNAL || this == ADMIN) return;
        if (this == GUEST) {
            if (file.getVisibility() != FileVisibility.PUBLIC) throw invalid();
            return;
        }
        if (!app.id().equals(file.getAppId())) throw ApiException.missing("File");
    }

    public void upload(Mode mode, String storage, String bucket, long size, String type, FileVisibility visibility) {
        if (this == INTERNAL || this == ADMIN) return;
        backend(storage, bucket);
        if (grant != null && (!storage.equals(destination().storageId()) || !bucket.equals(destination().bucket()))) throw denied();
        constraints(mode, size, type, visibility);
    }

    private void constraints(Mode mode, long size, String type, FileVisibility visibility) {
        if (size > app.maxSize()) throw denied();
        if (visibility == FileVisibility.PUBLIC) {
            if (grant != null && grant.visibility() != FileVisibility.PUBLIC) throw denied();
            permit(PUBLIC);
        }
        if (grant != null && (grant.mode() != mode || grant.visibility() != visibility
                || size > grant.maxSize() || (grant.contentType() != null && !grant.contentType().equals(type)))) throw denied();
    }

    public void session(UploadSession task) {
        session(task.getUploadId(), task.getAppId(), task.getSubject(), task.getRequestKey(), task.getSpaceCode(), task.getTotalSize(), task.getContentType(), task.getVisibility());
    }

    public void session(String id, String owner, String subject, String key, String spaceCode,
                        long size, String type, FileVisibility visibility) {
        if (this == INTERNAL || this == ADMIN) return;
        if (!appId().equals(owner) || grant != null && (!grant.key().equals(key)
                || !Objects.equals(grant.subject(), subject)
                || grant.uploadId() != null && !grant.uploadId().equals(id))) throw ApiException.missing("Upload");
        if (grant != null && !grant.space().equals(spaceCode)) throw denied();
        constraints(Mode.MULTIPART, size, type, visibility);
    }

    public String downloadToken(String id, String scope, Instant now, int seconds) {
        permit(READ);
        permit(SIGN);
        if (grant != null) throw denied();
        return AppTokens.sign(app.id(), app.secret(), AppTokens.Type.DOWNLOAD, now, seconds,
                Map.of("sub", id, "scope", scope));
    }
}
