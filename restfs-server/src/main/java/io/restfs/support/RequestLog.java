package io.restfs.support;

import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.codec.digest.DigestUtils;
import org.slf4j.MDC;
import org.springframework.web.servlet.HandlerMapping;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Only trusted categories, never request parameters, credentials or exception messages. */
public final class RequestLog {
    Traffic.Budget budget;
    static final String ATTRIBUTE = RequestLog.class.getName();
    private static final ThreadLocal<RequestLog> CURRENT = new ThreadLocal<>();
    private static final Set<String> METHODS = Set.of("GET","HEAD","PUT","POST","DELETE","OPTIONS","PROPFIND",
            "PROPPATCH","MOVE","COPY","MKCOL","LOCK","UNLOCK","PATCH","TRACE");
    final String rid = UUID.randomUUID().toString();
    final long start = System.nanoTime();
    final AtomicBoolean finished = new AtomicBoolean();
    final String method, protocol, client;
    String auth, route, appRef, space, reason, error, backend, storageRef, resourceRef;
    volatile String interruption;
    int failedItems;
    long bytesIn = -1, bytesOut = -1, firstByteMs = -1;

    RequestLog(HttpServletRequest req) {
        method = METHODS.contains(req.getMethod()) ? req.getMethod() : "OTHER";
        String path = req.getRequestURI().substring(req.getContextPath().length());
        String header = req.getHeader("Authorization");
        String agent = req.getHeader("User-Agent");
        client = agent == null ? "unknown" : agent.contains("RaiDrive") ? "raidrive"
                : agent.contains("Microsoft-WebDAV-MiniRedir") ? "windows"
                : agent.startsWith("curl/") ? "curl" : "unknown";
        auth = header == null ? "none" : header.regionMatches(true,0,"Basic ",0,6) ? "basic"
                : header.regionMatches(true,0,"Bearer ",0,7) ? "bearer" : "other";
        if (path.equals("/dav") || path.startsWith("/dav/")) {
            protocol = "dav";
            route = path.length() <= 5 ? "dav.root" : "dav.resource";
        } else {
            protocol = "http";
            route = path.startsWith("/api/v1/admin/") ? "admin" : path.startsWith("/api/v1/") ? "api"
                    : path.startsWith("/actuator/health") ? "health" : path.startsWith("/console") ? "static" : "unknown";
        }
    }

    static RequestLog current() { return CURRENT.get(); }

    static Runnable bind(RequestLog next) {
        var previous = CURRENT.get();
        String old = MDC.get("rid");
        if (next == null) { CURRENT.remove(); MDC.remove("rid"); }
        else { CURRENT.set(next); MDC.put("rid", next.rid); }
        return () -> {
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
            if (old == null) MDC.remove("rid"); else MDC.put("rid", old);
        };
    }

    public static String reference(String id) { return DigestUtils.sha256Hex(id).substring(0, 16); }

    public static void application(String id) {
        var ctx = current();
        if (ctx != null && id != null) ctx.appRef = reference(id);
    }

    public static void auth(String category) {
        if (current() != null) current().auth = category;
    }

    public static void resource(String id) {
        if (current() != null && id != null) current().resourceRef = reference(id);
    }

    public static void dav(String space, boolean root) {
        var ctx = current();
        if (ctx == null) return;
        ctx.route = root ? "dav.space" : "dav.item";
        if (space.matches("[a-z][a-z0-9_-]{0,63}")) ctx.space = space;
    }

    public static void storage(String backend, String ref) {
        var ctx = current();
        if (ctx != null) { ctx.backend = backend; ctx.storageRef = ref; }
    }

    public static void partial(int count) {
        if (current() != null) current().failedItems = count;
    }

    public static void reason(String code) {
        if (current() != null) current().reason = code;
    }

    public static void failure(Throwable ex) {
        if (current() != null) current().error = diagnostic(ex);
    }

    public static void interrupted(String reason) {
        if (current() != null && current().interruption == null) current().interruption = reason;
    }

    public static String diagnostic(Throwable ex) {
        var result = new StringBuilder(ex.getClass().getSimpleName());
        for (int i = 0; i < 3 && ex.getCause() != null; i++) {
            ex = ex.getCause();
            result.append('/').append(ex.getClass().getSimpleName());
        }
        for (var frame : ex.getStackTrace()) {
            if (frame.getClassName().startsWith("io.restfs.")) {
                result.append('@').append(frame.getClassName()).append('.').append(frame.getMethodName())
                        .append(':').append(frame.getLineNumber());
                break;
            }
        }
        return result.toString();
    }

    long elapsed() { return (System.nanoTime() - start) / 1_000_000; }

    String outcome(int status) {
        if (interruption != null) return "interrupted";
        if (status >= 500) return "failed";
        if (status == 401 && "credentials_required".equals(reason)) return "challenge";
        if (status == 401 || status == 403) return "denied";
        if (status >= 400) return "rejected";
        if (failedItems > 0) return "partial";
        return status >= 300 && status != 304 ? "redirect" : "success";
    }

    String summary(HttpServletRequest req, int status, String outcome, long elapsed) {
        if (protocol.equals("http") && req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String template
                && template.startsWith("/api/") && template.matches("[a-zA-Z0-9/._{}*-]{1,160}")) route = template;
        var line = new StringBuilder("http.complete rid=").append(rid).append(" protocol=").append(protocol)
                .append(" method=").append(method).append(" route=").append(route).append(" status=").append(status)
                .append(" auth=").append(auth).append(" outcome=").append(outcome).append(" durationMs=").append(elapsed);
        if (!client.equals("unknown")) line.append(" client=").append(client);
        if (resourceRef != null) line.append(" resourceRef=").append(resourceRef);
        if (reason != null) line.append(" reason=").append(reason);
        if (error != null) line.append(" error=").append(error);
        if (interruption != null) line.append(" interruptedBy=").append(interruption);
        if (appRef != null) line.append(" appRef=").append(appRef);
        if (space != null) line.append(" space=").append(space);
        if (backend != null) line.append(" backend=").append(backend).append(" storageRef=").append(storageRef);
        if (failedItems > 0) line.append(" failedItems=").append(failedItems);
        if (bytesIn >= 0) line.append(" bytesIn=").append(bytesIn);
        if (bytesOut >= 0) line.append(" bytesOut=").append(bytesOut);
        if (firstByteMs >= 0) line.append(" firstByteMs=").append(firstByteMs);
        return line.toString();
    }
}
