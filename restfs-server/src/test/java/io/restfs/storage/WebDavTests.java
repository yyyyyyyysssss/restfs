package io.restfs.storage;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class WebDavTests {
    @Test
    void probeRootAndReportSafeDiagnostics() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var status = new java.util.concurrent.atomic.AtomicInteger(207);
        server.createContext("/", e -> {
            try (e) {
                if (!"/".equals(e.getRequestURI().getPath()) || !"PROPFIND".equals(e.getRequestMethod())
                        || !"0".equals(e.getRequestHeaders().getFirst("Depth"))
                        || !e.getRequestHeaders().getFirst("Content-Type").contains("application/xml")
                        || !new String(e.getRequestBody().readAllBytes(), UTF_8).contains("resourcetype")) {
                    e.sendResponseHeaders(400, -1);
                    return;
                }
                e.getResponseHeaders().add("Location", "https://example.org/private");
                e.sendResponseHeaders(status.get(), -1);
            }
        });
        server.start();
        try (var dav = new WebDavStorageProvider("http://127.0.0.1:" + server.getAddress().getPort(),
                "test", "secret", Path.of("target", "webdav-test"), java.util.Map.of())) {
            dav.probe();
            var controller = new StorageAdminController(null, null);
            for (int code : List.of(200, 301, 401, 403, 404, 405, 500)) {
                status.set(code);
                var message = controller.failed(assertThrows(StorageException.class, dav::probe)).get("message");
                assertTrue(message.contains("PROPFIND HTTP " + code));
                assertFalse(message.contains("secret") || message.contains("private"));
            }
            assertFalse(controller.failed(new StorageException("secret")).get("message").contains("secret"));
        } finally { server.stop(0); }
    }

    private static String md5(String value) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(value.getBytes(UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static boolean digestMatches(com.sun.net.httpserver.HttpExchange e, String auth) {
        if (auth == null || !auth.startsWith("Digest ")) return false;
        var fields = new HashMap<String, String>();
        var matcher = java.util.regex.Pattern.compile("(\\w+)=\"?([^\", ]+)").matcher(auth);
        while (matcher.find()) fields.put(matcher.group(1), matcher.group(2));
        String uri = e.getRequestURI().toASCIIString();
        String expected = md5(md5("u:test:p") + ":testnonce:" + fields.get("nc") + ":" + fields.get("cnonce")
                + ":auth:" + md5(e.getRequestMethod() + ":" + uri));
        return uri.equals(fields.get("uri")) && expected.equals(fields.get("response"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void browseStreamAndAssemble(boolean digest) throws Exception {
        Path root = Path.of("target", "webdav-test");
        var data = new ConcurrentHashMap<String,byte[]>();
        data.put("/dav/my file.txt", "sample".getBytes(UTF_8));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/dav/", e -> {
            try (e) {
                String path = e.getRequestURI().getPath();
                String auth = e.getRequestHeaders().getFirst("Authorization");
                if (!(digest ? digestMatches(e, auth) : "Basic dTpw".equals(auth))) {
                    if (digest) e.getResponseHeaders().add("WWW-Authenticate",
                            "Digest realm=\"test\", nonce=\"testnonce\", algorithm=MD5, qop=\"auth\"");
                    e.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"test\"");
                    e.sendResponseHeaders(401, -1);
                    return;
                }
                switch (e.getRequestMethod()) {
                    case "PROPFIND" -> {
                        if (path.endsWith("/新 文件.txt") && !data.containsKey(path)) {
                            e.sendResponseHeaders(404,-1);
                            return;
                        }
                        byte[] xml = """
                            <d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href></d:response>
                            <d:response><d:href>/dav/my%20file.txt</d:href><d:propstat><d:prop>
                            <d:getcontentlength>6</d:getcontentlength></d:prop></d:propstat></d:response>
                            </d:multistatus>
                            """.getBytes(UTF_8);
                        e.sendResponseHeaders(207, xml.length);
                        e.getResponseBody().write(xml);
                    }
                    case "MKCOL" -> e.sendResponseHeaders(digest ? 201 : 405,-1);
                    case "PUT" -> {
                        if (path.endsWith("/新 文件.txt") && !"*".equals(e.getRequestHeaders().getFirst("If-None-Match"))) {
                            e.sendResponseHeaders(400,-1);
                            return;
                        }
                        data.put(path, e.getRequestBody().readAllBytes());
                        e.sendResponseHeaders(201,-1);
                    }
                    case "GET" -> {
                        var bytes = data.get(path);
                        e.sendResponseHeaders(200, bytes.length);
                        e.getResponseBody().write(bytes);
                    }
                    case "DELETE" -> {
                        data.remove(path);
                        e.sendResponseHeaders(204,-1);
                    }
                    default -> e.sendResponseHeaders(400,-1);
                }
            }
        });
        server.start();
        try (var dav = new WebDavStorageProvider("http://127.0.0.1:" + server.getAddress().getPort() + "/dav", "u", "p", root, java.util.Map.of("docs", ""))) {
            if (digest) {
                try (var wrong = new WebDavStorageProvider("http://127.0.0.1:" + server.getAddress().getPort() + "/dav/",
                        "u", "wrong", root, java.util.Map.of("docs", ""))) {
                    var error = assertThrows(WebDavStorageProvider.ProbeFailure.class, wrong::probe);
                    assertTrue(error.getMessage().contains("401"));
                    assertFalse(error.getMessage().contains("wrong"));
                }
            }
            dav.probe();
            assertEquals(List.of(new StorageBrowser.Item("my file.txt",false,6)),dav.browse("docs","",null).items());
            try (var in = dav.open(new ObjectKey("docs","ref","my file.txt"),1,3)) {
                assertEquals("amp", new String(in.readAllBytes(), UTF_8));
            }
            var key = new ObjectKey("docs", "a".repeat(32), null, "alpha");
            String id = dav.initiate(key, "text/plain");
            var second = dav.writePart(key,id,2, 2,() -> new ByteArrayInputStream("p2".getBytes(UTF_8)),2);
            var first = dav.writePart(key,id,1, 0,() -> new ByteArrayInputStream("p1".getBytes(UTF_8)),2);
            dav.complete(key,id,List.of(new StorageProvider.Part(1,first,2),new StorageProvider.Part(2,second,2)), "text/plain");
            dav.afterComplete(key,id);
            assertEquals("p1p2",new String(data.get("/dav/.restfs/app-alpha/aa/aa/"+key.key()),UTF_8));
            dav.delete(key);
            assertEquals(1, data.size());
            dav.delete(new ObjectKey("docs", "ref", "my file.txt"));
            assertTrue(data.isEmpty());
            var dest = new StorageBrowser.Destination("docs", "folder", "新 文件.txt");
            assertTrue(dav.createFile(dest, new ByteArrayInputStream("one".getBytes()), 3, "text/plain"));
            assertFalse(dav.createFile(dest, new ByteArrayInputStream("two".getBytes()), 3, "text/plain"));
            assertEquals("one", new String(data.get("/dav/folder/新 文件.txt"), UTF_8));
            try (var multi = new WebDavStorageProvider("http://127.0.0.1:" + server.getAddress().getPort() + "/dav",
                    "u", "p", root, java.util.Map.of("docs", "文档", "media", "Photos"))) {
                for (String bucket : List.of("docs", "media"))
                    multi.put(new ObjectKey(bucket, key.key(), null, "alpha"), "text/plain", bucket.getBytes(UTF_8));
                assertEquals("docs", new String(data.get("/dav/文档/" + key.managedPath()), UTF_8));
                assertEquals("media", new String(data.get("/dav/Photos/" + key.managedPath()), UTF_8));
            }
        } finally { server.stop(0); }
    }
}
