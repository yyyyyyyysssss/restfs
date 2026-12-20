package io.restfs.storage;

import io.restfs.api.ApiException;

import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.StandardAuthScheme;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.util.Timeout;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;

final class WebDavStorageProvider implements StorageProvider {
    private final String endpoint;
    private final LocalStorageProvider staging;
    private final CloseableHttpClient client;

    WebDavStorageProvider(String endpoint, String user, String password, Path root) {
        this.endpoint = endpoint.replaceFirst("/+$", "") + "/";
        var credentials = new BasicCredentialsProvider();
        credentials.setCredentials(new AuthScope(HttpHost.create(URI.create(this.endpoint))),
                new UsernamePasswordCredentials(user, password.toCharArray()));
        client = HttpClients.custom().disableRedirectHandling()
                .disableCookieManagement().disableAutomaticRetries().disableContentCompression()
                .setDefaultCredentialsProvider(credentials)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setTargetPreferredAuthSchemes(List.of(StandardAuthScheme.DIGEST, StandardAuthScheme.BASIC))
                        .setResponseTimeout(Timeout.ofSeconds(90))
                        .setConnectionRequestTimeout(Timeout.ofSeconds(15)).build()).build();
        staging = new LocalStorageProvider(root.toString());
    }

    @Override public StorageType type() { return StorageType.WEBDAV; }
    @Override public void close() {
        try { client.close(); } catch (IOException e) { throw new StorageException(e); }
    }

    private String path(ObjectKey key) { return key.bucket() + "/" + key.safeFilename(); }

    private HttpUriRequestBase request(String method, String relative) {
        return new HttpUriRequestBase(method, URI.create(endpoint + relative));
    }

    private ClassicHttpResponse send(HttpUriRequestBase request, int... expected) throws IOException {
        return send(null, request, expected);
    }

    private ClassicHttpResponse send(HttpClientContext context, HttpUriRequestBase request, int... expected) throws IOException {
        var response = client.executeOpen(null, request, context);
        for (int code : expected) if (code == response.getCode()) return response;
        try (response) { throw new IOException("WebDAV " + request.getMethod() + " HTTP " + response.getCode()); }
    }

    static final class ProbeFailure extends StorageException {
        ProbeFailure(String detail, IOException cause) {
            super("WebDAV PROPFIND " + detail, cause);
        }
    }

    void probe() {
        try (var response = client.executeOpen(null, propfind("", 0), null)) {
            int status = response.getCode();
            if (status == 207) return;
            String hint = switch (status) {
                case 301, 302, 303, 307, 308 -> "Use the final WebDAV URL after redirects";
                case 401 -> Arrays.stream(response.getHeaders("WWW-Authenticate"))
                        .anyMatch(h -> h.getValue().regionMatches(true, 0, "Digest", 0, 6))
                        ? "Digest authentication failed. Check credentials and the server authentication settings"
                        : "Check credentials and WWW-Authenticate (Digest or Basic)";
                case 403 -> "Check directory permissions and PROPFIND access";
                case 200, 404, 405, 501 -> "Check the WebDAV root URL and whether the server accepts PROPFIND";
                case 400, 415 -> "Server rejected the XML directory request";
                default -> "Expected HTTP 207 Multi-Status";
            };
            throw new ProbeFailure("HTTP " + status + ": " + hint, null);
        } catch (IOException e) {
            String hint = switch (e) {
                case java.net.SocketTimeoutException timeout -> "timed out. Check network and port from RestFS Server";
                case java.net.ConnectException refused -> "could not connect. Check the service, port and firewall";
                case java.net.UnknownHostException dns -> "could not resolve the server host";
                case java.net.NoRouteToHostException route -> "cannot reach the host from RestFS Server";
                case javax.net.ssl.SSLException tls -> "TLS failed. Check HTTPS and the certificate";
                default -> "connection failed (" + e.getClass().getSimpleName() + "). Check HTTP/HTTPS and port";
            };
            throw new ProbeFailure(hint, e);
        }
    }

    private String encode(String path) {
        return org.springframework.web.util.UriUtils.encodePath(path, StandardCharsets.UTF_8);
    }

    private String readPath(ObjectKey key) {
        return key.externalPath() == null ? path(key) : encode(key.externalPath());
    }

    private HttpUriRequestBase propfind(String relative, int depth) {
        var r = request("PROPFIND", relative);
        r.setHeader("Depth", Integer.toString(depth));
        r.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(
                "<propfind xmlns='DAV:'><prop><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>",
                ContentType.APPLICATION_XML));
        return r;
    }

    @Override public void change(Change c) {
        if (c.action() == Action.RMDIR) throw ApiException.invalid("WebDAV DELETE may remove a whole directory");
        String suffix = c.directory() ? "/" : "";
        var req = request(c.action() == Action.MKDIR ? "MKCOL" : "MOVE", encode(c.source()) + suffix);
        if (c.action() == Action.RENAME) {
            req.setHeader("Destination", endpoint + encode(c.target()) + suffix);
            req.setHeader("Overwrite", "F");
        }
        try (var response = send(req, 201, 204, 405, 412)) {
            if (response.getCode() >= 400) throw ApiException.conflict("Name already exists or operation unavailable");
        } catch (IOException e) { throw new StorageException(e); }
    }

    @Override public Page browse(String bucket, String path, String cursor) {
        String relative = path.isEmpty() ? "" : encode(path) + "/";
        var r = propfind(relative, 1);
        try (var response = send(r, 207)) {
            var factory = javax.xml.parsers.DocumentBuilderFactory.newNSInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            byte[] xml = response.getEntity().getContent().readNBytes(8 * 1024 * 1024 + 1);
            if (xml.length > 8 * 1024 * 1024) throw new IOException("WebDAV directory exceeds 8 MiB");
            var doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
            var nodes = doc.getElementsByTagNameNS("DAV:", "response");
            var base = URI.create(endpoint + relative);
            var entries = new ArrayList<Item>();
            for (int i = 0; i < nodes.getLength(); i++) {
                var entry = (org.w3c.dom.Element) nodes.item(i);
                var href = entry.getElementsByTagNameNS("DAV:", "href").item(0);
                if (href == null) continue;
                String full = base.resolve(href.getTextContent()).getPath();
                if (full == null || !full.startsWith(base.getPath())) continue;
                String name = full.substring(base.getPath().length()).replaceFirst("/+$", "");
                if (!StorageBrowser.valid(name)) continue;
                var size = entry.getElementsByTagNameNS("DAV:", "getcontentlength").item(0);
                boolean directory = full.endsWith("/") || entry.getElementsByTagNameNS("DAV:", "collection").getLength() > 0;
                var date = entry.getElementsByTagNameNS("DAV:", "getlastmodified").item(0);
                Long modified = null;
                if (date != null) try {
                    modified = java.time.ZonedDateTime.parse(date.getTextContent().strip(),
                            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                } catch (java.time.format.DateTimeParseException ignored) {}
                entries.add(new Item(name, directory, size == null || size.getTextContent().isBlank()
                        ? 0 : Long.parseLong(size.getTextContent().strip()), modified));
            }
            return StorageBrowser.page(entries, cursor);
        } catch (Exception e) { throw new StorageException(e); }
    }

    private void directory(HttpClientContext context, String path) {
        try (var ignored = send(context, propfind(path, 0), 207)) { }
        catch (IOException e) { throw new StorageException(e); }
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        String relative = encode(dest.path());
        var context = HttpClientContext.create();
        if (dest.parents() && !dest.folder().isEmpty()) {
            String parent = "";
            for (String segment : dest.folder().split("/")) {
                parent += encode(segment) + "/";
                try (var dir = send(context, request("MKCOL", parent), 201, 405)) {
                    if (dir.getCode() == 405) directory(context, parent);
                } catch (IOException e) { throw new StorageException(e); }
            }
        }
        // Authenticate on a repeatable request and check servers that ignore conditional PUT.
        try (var existing = send(context, propfind(relative, 0), 207, 404)) {
            if (!dest.replace() && existing.getCode() == 207) return false;
        } catch (IOException e) { throw new StorageException(e); }
        var put = request("PUT", relative);
        if (!dest.replace()) put.setHeader("If-None-Match", "*");
        put.setEntity(new InputStreamEntity(data, size, ContentType.parse(contentType)));
        try (var result = send(context, put, 200, 201, 204, 412)) {
            return result.getCode() != 412;
        } catch (IOException e) { throw new StorageException(e); }
    }

    @Override public String upload(ObjectKey key, String contentType, Supplier<InputStream> data, long size) {
        String dir = key.bucket() + "/";
        // Authenticate before sending the non-repeatable PUT stream. Never share a context across uploads.
        var context = HttpClientContext.create();
        try {
            try (var mkdir = send(context, request("MKCOL", dir), 201, 405)) {
                if (mkdir.getCode() == 405) directory(context, dir);
            }
            var put = request("PUT", path(key));
            try (var stream = data.get()) {
                put.setEntity(new InputStreamEntity(stream, size, ContentType.APPLICATION_OCTET_STREAM));
                try (var response = send(context, put, 200, 201, 204)) { return etag(response, key); }
            }
        } catch (IOException e) { throw new StorageException(e); }
    }

    private String etag(ClassicHttpResponse response, ObjectKey key) {
        var tag = response.getFirstHeader("ETag");
        return tag == null ? key.key() : tag.getValue().replace("\"", "");
    }

    @Override public String initiate(ObjectKey key, String contentType) { return staging.initiate(key, contentType); }
    @Override public String writePart(ObjectKey key, String id, int n, Supplier<InputStream> data, long size) {
        return staging.writePart(key, id, n, data, size);
    }

    @Override public Optional<String> complete(ObjectKey key, String id, List<Part> parts) {
        var dir = staging.stagingDirectory(key);
        long size = parts.stream().mapToLong(Part::size).sum();
        upload(key, "application/octet-stream", () -> {
            var iterator = parts.iterator();
            return new SequenceInputStream(new Enumeration<InputStream>() {
                public boolean hasMoreElements() { return iterator.hasNext(); }
                public InputStream nextElement() {
                    var part = iterator.next();
                    Path path = dir.resolve(Integer.toString(part.number()));
                    try {
                        if (Files.size(path) != part.size()) throw new EOFException("Incomplete staged part");
                        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
                    } catch (IOException e) { throw new StorageException(e); }
                }
            });
        }, size);
        return Optional.empty();
    }

    @Override public void afterComplete(ObjectKey key, String id) { staging.abort(key, id); }
    @Override public void abort(ObjectKey key, String id) { staging.abort(key, id); }

    @Override public Optional<Metadata> stat(ObjectKey key) {
        try (var r = send(request("HEAD", readPath(key)), 200, 404)) {
            if (r.getCode() == 404) return Optional.empty();
            var length = r.getFirstHeader("Content-Length");
            if (length == null) throw new IOException("Missing WebDAV size");
            return Optional.of(new Metadata(etag(r, key), Long.parseLong(length.getValue())));
        } catch (IOException | NumberFormatException e) { throw new StorageException(e); }
    }

    @Override public InputStream open(ObjectKey key, long offset, long length) {
        if (length == 0) return InputStream.nullInputStream();
        var get = request("GET", readPath(key));
        long end = Math.addExact(offset, length - 1);
        get.setHeader("Range", "bytes=" + offset + "-" + end);
        try {
            var response = send(get, 200, 206);
            try {
                var body = response.getEntity().getContent();
                if (response.getCode() == 200) body.skipNBytes(offset);
                else {
                    var range = response.getFirstHeader("Content-Range");
                    if (range == null || !range.getValue().startsWith("bytes " + offset + "-" + end + "/"))
                        throw new IOException("Invalid WebDAV range");
                }
                return new RangeInputStream(new FilterInputStream(body) {
                    @Override public void close() throws IOException { response.close(); }
                }, length);
            } catch (IOException | RuntimeException e) { response.close(); throw e; }
        } catch (IOException e) { throw new StorageException(e); }
    }

    @Override public Metadata put(ObjectKey key, String type, byte[] bytes) {
        return new Metadata(upload(key, type, () -> new ByteArrayInputStream(bytes), bytes.length), bytes.length);
    }

    @Override public void deleteWithVariants(ObjectKey key, Set<String> names) {
        for (String name : names) delete(new ObjectKey(key.bucket(), name));
        delete(key);
    }

    @Override public void delete(ObjectKey key) {
        try (var ignored = send(request("DELETE", readPath(key)), 200, 204, 404)) { }
        catch (IOException e) { throw new StorageException(e); }
    }
}
