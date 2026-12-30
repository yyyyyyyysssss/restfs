package io.restfs.auth;

import io.restfs.support.RequestLog;
import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;

import static io.restfs.auth.Access.*;
import static io.restfs.auth.AppRegistry.Permission.*;
import static io.restfs.auth.AppTokens.Type;

@Component
@Order(-100)
public class AppAuthFilter extends OncePerRequestFilter {
    private static final Pattern PART = Pattern.compile("uploads/[^/]+/parts/[^/]+");
    private static final Pattern SESSION = Pattern.compile("uploads/[^/]+");
    private final ConsoleSessions sessions;
    private final org.springframework.beans.factory.ObjectProvider<io.restfs.upload.UploadService> uploads;
    private final TokenVerifier verifier;
    private final byte[] adminToken;
    @Value("${restfs.metrics-token:}")
    private String metricsToken;

    AppAuthFilter(ConsoleSessions sessions, TokenVerifier verifier,
                  org.springframework.beans.factory.ObjectProvider<io.restfs.upload.UploadService> uploads, @Value("${restfs.auth.admin-token:}") String token,
                  @Value("${restfs.auth.master-key}") String master) {
        this.sessions = sessions;
        this.uploads = uploads;
        this.verifier = verifier;
        if (!token.isBlank() && (!token.matches("[A-Za-z0-9_-]{43}") || token.equals(master))) {
            throw new IllegalArgumentException("Generate a separate RESTFS_ADMIN_TOKEN with --admin-token");
        }
        this.adminToken = token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("X-Content-Type-Options", "nosniff");
        var mapping = req.getHttpServletMapping();
        if (mapping != null && WebDavServlet.NAME.equals(mapping.getServletName())) {
            chain.doFilter(req, res);
            return;
        }
        if (req.getRequestURI().startsWith(req.getContextPath() + "/api/v1/admin/"))
            res.setHeader("Cache-Control", "no-store");
        try {
            var access = authorize(req);
            bind(access);
            try {
                io.restfs.support.Traffic.api(req, access == ADMIN || access == GUEST ? null : access.appId(), () -> {
                    if ("PUT".equals(req.getMethod())) {
                        String route = req.getRequestURI().substring(req.getContextPath().length() + "/api/v1/uploads/".length());
                        return uploads.getObject().partStorage(route.substring(0, route.indexOf('/')));
                    }
                    return access.grantExpiry() == null ? null : access.defaultStorage(null);
                });
            } catch (RuntimeException ex) {
                clear();
                throw ex;
            }
            if (access != ADMIN && access != GUEST) RequestLog.application(access.appId());
        } catch (org.springframework.dao.DataAccessException ex) {
            RequestLog.reason("database_unavailable");
            RequestLog.failure(ex);
            res.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return;
        } catch (ApiException ex) {
            var code = ex.getCode();
            RequestLog.reason(code.name());
            if (code == ErrorCode.RATE_LIMITED) res.setHeader("Retry-After","1");
            if (code == ErrorCode.UNAUTHENTICATED) res.setHeader("WWW-Authenticate", "Bearer");
            res.setStatus(code.status().value());
            res.setContentType("application/json");
            res.getWriter().write("{\"code\":\"" + code.name() + "\"}");
            return;
        }
        try {
            chain.doFilter(req, res);
        } finally {
            clear();
        }
    }

    private Access authorize(HttpServletRequest req) {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        String method = req.getMethod();
        boolean get = method.equals("GET") || method.equals("HEAD");
        if (get && (path.equals("/actuator/health") || path.equals("/actuator/health/liveness")
                || path.equals("/actuator/health/readiness"))) return GUEST;
        if (path.contains("%") || path.contains(";") || path.contains("//") || path.contains("/.")) throw denied();
        if (get && (path.equals("/console") || path.startsWith("/console/") || path.equals("/favicon.ico"))) return GUEST;
        if (method.equals("POST") && path.equals(ConsoleSessions.LOGIN)) return GUEST;
        if (path.startsWith("/api/v1/admin/") && req.getHeader("Authorization") == null) {
            RequestLog.auth("session");
            sessions.authorize(req, get);
            return ADMIN;
        }
        if (get && path.startsWith("/api/v1/signed/")) {
            RequestLog.auth("signed");
            try {
                var token = verifier.verify(path.substring("/api/v1/signed/".length()));
                if (token.type() != Type.DOWNLOAD) throw invalid();
                token.access().download(token.claims().getSubject(), token.claims().getStringClaim("scope"),
                        token.claims().getExpirationTime().toInstant());
                return token.access();
            } catch (ApiException | java.text.ParseException ex) {
                throw new ApiException(ErrorCode.INVALID_SIGNATURE, "Invalid or expired URL");
            }
        }
        var headers = Collections.list(req.getHeaders("Authorization"));
        if (headers.isEmpty() && get && path.matches("/api/v1/files/[^/]+/content")) return GUEST;
        if (headers.size() != 1 || !headers.getFirst().regionMatches(true, 0, "Bearer ", 0, 7)) throw invalid();
        String credential = headers.getFirst().substring(7);
        if (method.equals("POST") && path.equals(AppAdminController.PATH)) {
            if (adminToken == null) throw denied();
            if (!MessageDigest.isEqual(adminToken, credential.getBytes(StandardCharsets.UTF_8))) throw invalid();
            return ADMIN;
        }
        if (get && path.equals("/actuator/prometheus") && !metricsToken.isBlank()
                && MessageDigest.isEqual(metricsToken.getBytes(StandardCharsets.UTF_8),
                        credential.getBytes(StandardCharsets.UTF_8))) return GUEST;
        var token = verifier.verify(credential);
        var access = token.access();
        if (token.type() == Type.DOWNLOAD) throw denied();
        if (token.type() == Type.UPLOAD) access.permit(GRANT);
        if (path.startsWith("/api/v1/")) {
            String route = path.substring(8);
            if (get && (route.equals("storages") || route.equals("upload-capabilities"))) return access;
            boolean create = method.equals("POST") && (route.equals("files") || route.equals("uploads"));
            if (create || method.equals("PUT") && PART.matcher(route).matches()
                    || (get || method.equals("DELETE")) && SESSION.matcher(route).matches()
                    || method.equals("POST") && route.matches("uploads/[^/]+/complete")) {
                access.permit(UPLOAD);
                access.checkRoute(route.equals("files") ? Mode.SIMPLE : Mode.MULTIPART, create);
                return access;
            }
            if (token.type() != Type.APP) throw denied();
            if (get && route.matches("files/[^/]+(/content)?")) access.permit(READ);
            else if (method.equals("POST") && route.equals("files/check")) access.permit(CHECK);
            else if (method.equals("DELETE") && route.matches("files/[^/]+")) access.permit(DELETE);
            else if (method.equals("POST") && route.matches("files/[^/]+/signed-urls")) {
                access.permit(READ);
                access.permit(SIGN);
            } else throw denied();
        } else if (get && path.startsWith("/actuator/") && token.type() == Type.APP) {
            access.permit(MONITOR);
        } else throw denied();
        return access;
    }
}
