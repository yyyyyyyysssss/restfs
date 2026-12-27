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

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;

final class WebDavStorageProvider extends StagedStorageProvider {
    private final String endpoint;
    private final CloseableHttpClient client;

    private final Map<String,String> folders;

    WebDavStorageProvider(String endpoint, String user, String password, Path root, Map<String,String> folders) {
        super(root);
        this.folders = Map.copyOf(folders);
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
    }

    @Override public StorageType type() { return StorageType.WEBDAV; }
    @Override public void close() {
        try { client.close(); } catch (IOException e) { throw new StorageException(e); }
    }

    private String folder(String bucket) {
        String name = folders.getOrDefault(bucket, bucket);
        return name.isEmpty() ? "" : encode(name) + "/";
    }

    private String path(ObjectKey key) { return folder(key.bucket()) + managedLayout().path(key); }

    private HttpUriRequestBase request(String method, String relative) {
        var request = new HttpUriRequestBase(method, URI.create(endpoint + relative));
        if (DavLoop.chain() != null) request.setHeader(DavLoop.HEADER, DavLoop.chain());
        return request;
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
        return key.externalPath() == null ? path(key) : folder(key.bucket()) + encode(key.externalPath());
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
        changeInFolder(c, c.path());
    }

    @Override public void moveExternal(Change c, String targetFolder) {
        changeInFolder(c, targetFolder);
    }

    private void changeInFolder(Change c, String targetFolder) {
        if (c.action() == Action.RMDIR) throw ApiException.invalid("WebDAV DELETE may remove a whole directory");
        String suffix = c.directory() ? "/" : "";
        var req = request(c.action() == Action.MKDIR ? "MKCOL" : "MOVE", folder(c.bucket()) + encode(c.source()) + suffix);
        if (c.action() == Action.RENAME) {
            var dest = new Destination(c.bucket(), targetFolder, c.newName());
            req.setHeader("Destination", endpoint + folder(c.bucket()) + encode(dest.path()) + suffix);
            req.setHeader("Overwrite", "F");
        }
        try (var response = send(req, 201, 204, 405, 412)) {
            if (response.getCode() >= 400) throw ApiException.conflict("Name already exists or operation unavailable");
        } catch (IOException e) { throw new StorageException(e); }
    }

    @Override public void scan(String bucket, String path, java.util.function.Consumer<Item> accept) {
        String relative = folder(bucket) + (path.isEmpty() ? "" : encode(path) + "/");
        var r = propfind(relative, 1);
        try (var response = send(r, 207)) {
            readDirectory(response.getEntity().getContent(), URI.create(endpoint + relative), accept);
        } catch (ApiException e) { throw e; }
        catch (Exception e) { throw new StorageException(e); }
    }

    private static String propertyText(XMLStreamReader reader) throws XMLStreamException {
        var value = new StringBuilder();
        while (reader.hasNext()) {
            int event = reader.next();
            if (reader.isEndElement()) return value.toString();
            if (reader.isCharacters()) {
                if (value.length() + reader.getTextLength() > 16384)
                    throw new XMLStreamException("WebDAV property too large");
                value.append(reader.getText());
            } else if (event != XMLStreamConstants.COMMENT && event != XMLStreamConstants.PROCESSING_INSTRUCTION) {
                throw new XMLStreamException("Invalid WebDAV property");
            }
        }
        throw new XMLStreamException("Incomplete WebDAV property");
    }

    static void readDirectory(InputStream input, URI base, java.util.function.Consumer<Item> accept)
            throws XMLStreamException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var reader = factory.createXMLStreamReader(input);
        try {
            String href = null, size = null, date = null;
            boolean collection = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD)
                    throw new XMLStreamException("DTD not allowed");
                if ((!reader.isStartElement() && !reader.isEndElement()) || !"DAV:".equals(reader.getNamespaceURI())) continue;
                String tag = reader.getLocalName();
                if (reader.isStartElement()) {
                    switch (tag) {
                        case "response" -> { href = size = date = null; collection = false; }
                        case "href" -> { if (href == null) href = propertyText(reader); }
                        case "collection" -> collection = true;
                        case "getcontentlength" -> size = propertyText(reader).strip();
                        case "getlastmodified" -> date = propertyText(reader).strip();
                    }
                } else if ("response".equals(tag) && href != null) {
                    String full = base.resolve(href).getPath();
                    if (full == null || !full.startsWith(base.getPath())) continue;
                    String name = full.substring(base.getPath().length()).replaceFirst("/+$", "");
                    if (name.isEmpty() || name.contains("/")) continue;
                    Long modified = null;
                    if (date != null) try {
                        modified = java.time.ZonedDateTime.parse(date,
                                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                    } catch (java.time.format.DateTimeParseException ignored) {}
                    accept.accept(new Item(name, collection || full.endsWith("/"),
                            size == null || size.isEmpty() ? 0 : Long.parseLong(size), modified));
                }
            }
        } finally { reader.close(); }
    }

    private void directory(HttpClientContext context, String path) {
        try (var ignored = send(context, propfind(path, 0), 207)) { }
        catch (IOException e) { throw new StorageException(e); }
    }

    @Override
    public boolean createFile(Destination dest, InputStream data, long size, String contentType) {
        String relative = folder(dest.bucket()) + encode(dest.path());
        var context = HttpClientContext.create();
        if (dest.parents() && !dest.folder().isEmpty()) {
            String parent = folder(dest.bucket());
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
        String parent = path(key).substring(0, path(key).lastIndexOf('/'));
        // Authenticate before sending the non-repeatable PUT stream. Never share a context across uploads.
        var context = HttpClientContext.create();
        try {
            String dir = "";
            for (String part : parent.split("/")) {
                dir += part + "/";
                try (var mkdir = send(context, request("MKCOL", dir), 201, 405)) {
                    if (mkdir.getCode() == 405) directory(context, dir);
                }
            }
            var put = request("PUT", path(key));
            try (var stream = data.get()) {
                put.setEntity(new InputStreamEntity(stream, size, ContentType.parse(contentType)));
                try (var response = send(context, put, 200, 201, 204)) { return etag(response, key); }
            }
        } catch (IOException e) { throw new StorageException(e); }
    }

    private String etag(ClassicHttpResponse response, ObjectKey key) {
        var tag = response.getFirstHeader("ETag");
        return tag == null ? key.key() : tag.getValue().replace("\"", "");
    }

    @Override public Optional<Metadata> stat(ObjectKey key) {
        try (var r = send(request("HEAD", readPath(key)), 200, 404)) {
            if (r.getCode() == 404) return Optional.empty();
            var length = r.getFirstHeader("Content-Length");
            if (length == null) throw new IOException("Missing WebDAV size");
            return Optional.of(new Metadata(etag(r, key), Long.parseLong(length.getValue())));
        } catch (IOException | NumberFormatException e) { throw new StorageException(e); }
    }

    @Override public InputStream open(ObjectKey key, long offset, long length) {
        long end = RangeInputStream.endExclusive(offset, length) - 1;
        if (length == 0) return InputStream.nullInputStream();
        var get = request("GET", readPath(key));
        get.setHeader("Range", "bytes=" + offset + "-" + end);
        get.setHeader("Accept-Encoding", "identity");
        try {
            return rangeBody(get, send(get, 200, 206), offset, length);
        } catch (IOException e) {
            throw new StorageException(e);
        }
    }

    static InputStream rangeBody(HttpUriRequestBase get, ClassicHttpResponse response,
                                 long offset, long length) throws IOException {
        try {
            var entity = response.getEntity();
            if (entity == null) throw new IOException("Missing WebDAV response body");
            long size = entity.getContentLength();
            boolean partial = response.getCode() == 206;
            if (partial) {
                var range = response.getFirstHeader("Content-Range");
                if (range == null || !RangeInputStream.matches(range.getValue(), offset, offset + length - 1)
                        || (size >= 0 && size != length)) throw new IOException("Invalid WebDAV range");
            } else if (size >= 0 && size < offset + length) {
                throw new EOFException("Incomplete WebDAV object");
            }
            var body = entity.getContent();
            // Some DAV servers ignore Range. Skip only on a full response.
            if (!partial && offset > 0) body.skipNBytes(offset);
            return new RangeInputStream(body, length) {
                @Override protected void closeSource(boolean complete) throws IOException {
                    // Closing an HTTP entity normally can drain a multi-GB tail after a seek.
                    if (!complete || (!partial && size != offset + length)) get.cancel();
                    response.close();
                }
            };
        } catch (IOException | RuntimeException failure) {
            get.cancel();
            try { response.close(); } catch (IOException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    @Override public Metadata put(ObjectKey key, String type, byte[] bytes) {
        return new Metadata(upload(key, type, () -> new ByteArrayInputStream(bytes), bytes.length), bytes.length);
    }

    @Override public void deleteWithVariants(ObjectKey key, Set<String> names) {
        for (String name : names) delete(key.sibling(name));
        delete(key);
    }

    @Override public void deleteDavCollection(String bucket, String path) {
        StorageBrowser.validate(path);
        // Recheck the unfiltered listing. The browser hides names outside its
        // supported character set, but upstream DELETE would also remove them.
        scan(bucket, path, child -> { throw ApiException.conflict("Folder is not empty"); });
        try (var ignored = send(request("DELETE", folder(bucket) + encode(path) + "/"), 200, 204)) { }
        catch (IOException e) { throw new StorageException(e); }
    }

    @Override public void delete(ObjectKey key) {
        try (var ignored = send(request("DELETE", readPath(key)), 200, 204, 404)) { }
        catch (IOException e) { throw new StorageException(e); }
    }
}
