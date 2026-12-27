package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.storage.*;
import jakarta.servlet.http.*;
import io.restfs.support.RequestLog;
import io.restfs.support.ResourcePolicies;
import io.restfs.support.Traffic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

import static io.restfs.auth.AppRegistry.WebdavMode.*;

final class WebDavServlet extends HttpServlet {
    static final String NAME = "restfsWebDav";
    private static final Set<String> WRITE = Set.of("PUT","MKCOL","DELETE","COPY","MOVE","PROPPATCH");
    private final AppRegistry apps;
    private final StorageRegistry storage;
    private final PhysicalFiles files;
    private final DirectoryUpload staging;
    private final long limit;
    private final ResourcePolicies policies;

    @Configuration(proxyBeanMethods = false)
    static class Registration {
        @Bean
        ServletRegistrationBean<WebDavServlet> webDav(AppRegistry apps, StorageRegistry storage,
                PhysicalFiles files, DirectoryUpload staging, ResourcePolicies policies, @Value("${restfs.upload.max-size:10737418240}") long limit) {
            var registration = new ServletRegistrationBean<>(new WebDavServlet(apps, storage, files, staging, policies, limit), "/dav/*");
            registration.setName(NAME);
            return registration;
        }
    }

    private WebDavServlet(AppRegistry apps, StorageRegistry storage, PhysicalFiles files, DirectoryUpload staging, ResourcePolicies policies, long limit) {
        this.policies = policies;
        this.staging = staging;
        this.apps = apps;
        this.storage = storage;
        this.files = files;
        this.limit = limit;
    }

    static final class Failure extends RuntimeException {
        final int status;
        Failure(int status) { this.status = status; }
    }

    record User(String id, List<AppRegistry.Location> spaces, boolean write, long limit, ResourcePolicies.Policy policy) {}

    private static Failure reject(int status, String reason) {
        RequestLog.reason(reason);
        return new Failure(status);
    }

    // Called only after AppSecrets.key rejects the value. Never log any part of the credential.
    private static String invalidSecretReason(String value) {
        if (value.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c)))
            return "basic_secret_whitespace";
        if (value.codePoints().anyMatch(c -> c < 32 || c >= 127))
            return "basic_secret_non_ascii_or_control";
        if (value.matches("[A-Za-z0-9_-]{43}=")) return "basic_secret_padding";
        if (!value.matches("[A-Za-z0-9_-]+")) return "basic_secret_invalid_characters";
        if (value.length() < 43) return "basic_secret_too_short";
        if (value.length() > 43) return "basic_secret_too_long";
        return "basic_secret_noncanonical";
    }

    private User authenticate(HttpServletRequest req) {
        var headers = req.getHeaders("Authorization");
        if (!headers.hasMoreElements()) throw reject(401, "credentials_required");
        String header = headers.nextElement();
        if (headers.hasMoreElements() || !header.regionMatches(true, 0, "Basic ", 0, 6))
            throw reject(401, "unsupported_scheme");
        String basic;
        try {
            basic = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw reject(401, "basic_invalid_base64");
        }
        int colon = basic.indexOf(':');
        if (colon < 0) throw reject(401, "basic_missing_separator");
        if (colon == 0 || colon > 64) throw reject(401, "basic_invalid_username");
        if (colon == basic.length() - 1) throw reject(401, "basic_empty_password");
        String password = basic.substring(colon + 1);
        String id = basic.substring(0, colon);
        boolean independent = password.matches("[A-Za-z0-9]{24}");
        byte[] secret;
        try {
            secret = independent ? AppRegistry.davHash(id, password) : AppSecrets.key(password);
        } catch (IllegalArgumentException e) {
            throw reject(401, invalidSecretReason(password));
        }
        try {
            var app = apps.get(id);
            if (independent != (app.davHash() != null)
                    || !MessageDigest.isEqual(independent ? app.davHash() : app.secret(), secret))
                throw reject(401, "credentials_rejected");
            RequestLog.application(app.id());
            if (app.webdavMode() == null || app.webdavMode() == OFF) throw reject(403, "dav_disabled");
            return new User(app.id(), app.locations(), app.webdavMode() == READ_WRITE, Math.min(limit, app.maxSize()), policies.get("app:" + app.id()));
        } catch (ApiException | IllegalArgumentException e) {
            throw reject(401, "credentials_rejected");
        }
    }

    @Override protected void service(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String method = req.getMethod();
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
        if ("OPTIONS".equals(method)) res.setHeader("DAV", "1");
        try {
            var user = authenticate(req);
            if (DavLoop.detected(req.getHeader(DavLoop.HEADER))) throw new Failure(508);
            if (!WRITE.contains(method) && !Set.of("GET","HEAD","OPTIONS","PROPFIND","POST","PATCH","TRACE").contains(method))
                throw new Failure(501);
            if (!user.write() && WRITE.contains(method)) throw reject(403, "read_only");
            if (req.getHeader("If") != null) throw new Failure(412);
            var path = DavPath.parse(req.getContextPath(), req.getRequestURI(), user);
            Traffic.dav(user.id(), path.location() == null ? null : path.location().storageId(), req);
            if (!user.policy().permits(method)) throw reject(403,"dav_permission");
            if (path.location() != null) RequestLog.dav(path.location().space(), path.path().isEmpty());
            if (WRITE.contains(method) && path.root()) throw new Failure(403);
            if (method.equals("OPTIONS") && path.root()) {
                res.setHeader("Allow", "OPTIONS, PROPFIND");
                return;
            }
            if (path.location() == null) {
                if (method.equals("PROPFIND")) DavProperties.find(req, res, path, null, user);
                else disallow(res, "OPTIONS, PROPFIND");
                return;
            }
            var loc = path.location();
            var provider = storage.require(loc.storageId());
            storage.bucket(loc.storageId(), loc.bucket());
            var dav = new DavFiles(provider, files, staging, path, req, res);
            if (user.policy().davScope().equals("APP")) dav.ensureRoot(method);
            switch (method) {
                case "PROPFIND" -> DavProperties.find(req, res, path, dav, user);
                case "PROPPATCH" -> {
                    var info = dav.infoRequired();
                    DavRead.conditions(req, info, false);
                    DavProperties.patch(req, res, path, info.collection());
                }
                case "OPTIONS" -> res.setHeader("Allow", dav.allow(user));
                case "GET", "HEAD" -> {
                    if (dav.existing().directory()) disallow(res, dav.allow(user));
                    else DavRead.send(req, res, dav.infoRequired(), provider, path);
                }
                case "PUT", "DELETE", "MKCOL" -> dav.write(user, null);
                case "COPY", "MOVE" -> {
                    var to = DavPath.destination(req, user, path);
                    if (!loc.equals(to.location())) DavTransfer.CROSS_SPACE.execute(dav,user,to);
                    else DavTransfer.SAME_SPACE.execute(dav,user,to);
                }
                default -> disallow(res, dav.allow(user));
            }
        } catch (RuntimeException e) {
            int status = status(e);
            if (status >= 500) RequestLog.failure(e);
            if (res.isCommitted()) throw new IOException("DAV response interrupted", e);
            res.resetBuffer();
            if (status != 416) {
                for (String name : List.of("Content-Length","Content-Range","Content-Type","ETag","Last-Modified"))
                    res.setHeader(name, null);
            }
            if (status == 429) res.setHeader("Retry-After","1");
            if (status == 401) res.setHeader("WWW-Authenticate", "Basic realm=\"RestFS WebDAV\"");
            res.setStatus(status);
        } finally {
            DavLoop.clear();
        }
    }

    static int status(RuntimeException e) {
        if (e instanceof Failure f) return f.status;
        if (e instanceof ApiException a) return a.getCode().status().value();
        if (e instanceof StorageException) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof java.net.SocketTimeoutException) return 504;
                if (cause instanceof java.nio.file.AccessDeniedException) return 403;
            }
            return 502;
        }
        if (e instanceof org.springframework.dao.DataAccessException) return 503;
        if (e instanceof UnsupportedOperationException) return 501;
        return 500;
    }

    private static void disallow(HttpServletResponse res, String allow) {
        res.setHeader("Allow", allow);
        throw new Failure(405);
    }
}
