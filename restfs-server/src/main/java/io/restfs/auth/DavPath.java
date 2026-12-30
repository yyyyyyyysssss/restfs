package io.restfs.auth;

import io.restfs.storage.*;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static io.restfs.auth.WebDavServlet.*;

record DavPath(String base, AppRegistry.Location location, String path, String prefix) {
    DavPath(String base, AppRegistry.Location location, String path) { this(base,location,path,""); }
    String physical() { return physical(path); }
    String physicalParent() { return physical(parent()); }
    private String physical(String value) {
        return prefix.isEmpty() ? value : value.isEmpty() ? prefix : prefix + "/" + value;
    }
    static DavPath parse(String context, String raw, User user) {
        String base = context + "/dav/";
        if (raw.equals(context + "/dav") || raw.equals(base)) return new DavPath(base, null, "");
        if (!raw.startsWith(base) || raw.contains("//") || raw.contains(";")) throw new Failure(400);
        String rest = raw.substring(base.length(), raw.endsWith("/") ? raw.length() - 1 : raw.length());
        var parts = rest.split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            try { parts[i] = UriUtils.decode(parts[i], StandardCharsets.UTF_8); }
            catch (IllegalArgumentException e) { throw new Failure(400); }
            if (!StorageBrowser.valid(parts[i]) || parts[i].contains("\uFFFD")) throw new Failure(400);
        }
        var loc = user.spaces().stream().filter(l -> l.space().equals(parts[0])).findFirst()
                .orElseThrow(() -> new Failure(404));
        String path = String.join("/", Arrays.copyOfRange(parts, 1, parts.length));
        if (!path.isEmpty()) StorageBrowser.validate(path);
        var result = new DavPath(base, loc, path, user.policy().prefix(user.id()));
        if (!result.physical().isEmpty()) StorageBrowser.validate(result.physical());
        return result;
    }

    static DavPath destination(HttpServletRequest req, User user, DavPath from) {
        String header = req.getHeader("Destination");
        if (header == null || Collections.list(req.getHeaders("Destination")).size() != 1) throw new Failure(400);
        URI uri;
        try { uri = URI.create(header); }
        catch (IllegalArgumentException e) { throw new Failure(400); }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null
                || uri.getRawPath() == null || header.startsWith("//")) throw new Failure(400);
        if (uri.isAbsolute()) {
            int port = uri.getPort() < 0 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
            String serverHost = stripBrackets(req.getServerName());
            String targetHost = stripBrackets(uri.getHost());
            if (!req.getScheme().equalsIgnoreCase(uri.getScheme()) || !serverHost.equalsIgnoreCase(targetHost)
                    || req.getServerPort() != port) throw new Failure(403);
        }
        var to = parse(req.getContextPath(), uri.getRawPath(), user);
        if (to.root()) throw new Failure(403);
        if (!from.location.equals(to.location)) return to;
        String a = from.path.toLowerCase(Locale.ROOT), b = to.path.toLowerCase(Locale.ROOT);
        if (a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/")) throw new Failure(403);
        return to;
    }

    private static String stripBrackets(String host) {
        if (host == null) return "";
        return host.startsWith("[") && host.endsWith("]") && host.length() > 2
                ? host.substring(1, host.length() - 1) : host;
    }

    boolean root() { return path.isEmpty(); }
    String name() { return root() ? (location == null ? "RestFS" : location.space()) : path.substring(path.lastIndexOf('/') + 1); }
    String parent() { return path.substring(0, Math.max(0, path.lastIndexOf('/'))); }
    String bucket() { return location.bucket(); }
    DavPath child(String name) {
        String next = root() ? name : path + "/" + name;
        StorageBrowser.validate(next);
        return new DavPath(base, location, next, prefix);
    }
    String href(boolean directory) {
        if (location == null) return base;
        String prefix = base + location.space() + "/";
        return root() ? prefix : prefix + UriUtils.encodePath(path, StandardCharsets.UTF_8).replace(";", "%3B")
                + (directory ? "/" : "");
    }
    ObjectKey key() { return new ObjectKey(bucket(), DigestUtils.sha256Hex(physical()), physical()); }
    StorageBrowser.Destination destination(boolean replace) {
        return new StorageBrowser.Destination(bucket(), physicalParent(), name(), false, replace);
    }
    PhysicalFiles.Target target() { return new PhysicalFiles.Target(location.storageId(), bucket(), physical()); }
}
