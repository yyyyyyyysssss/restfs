package io.restfs;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "restfs.auth.master-key=" + TestApps.MASTER,
        "spring.datasource.url=jdbc:h2:mem:dav;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "file.bucket=restfs","file.buckets=atlas","file.root=target/dav-tests"
})
class WebDavServerTests {
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @AfterEach void close() { client.close(); }
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private String id;
    private final String dir = "default/" + UUID.randomUUID();
    private String url(String path) { return "http://localhost:" + port + "/dav/" + path; }

    private void mode(String mode) throws Exception {
        id = UUID.randomUUID().toString();
        TestApps.seed(db,id);
        db.update("UPDATE app SET webdav_mode=?, permissions='READ', max_size=8 WHERE app_id=?",mode,id);
        db.update("DELETE FROM app_space WHERE app_id=? AND space_code NOT IN ('default','local-atlas')", id);
    }

    private HttpResponse<String> call(int expected, String method, String path, String body, String... headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(url(path)));
        if (id != null) builder.header("Authorization","Basic " +
                Base64.getEncoder().encodeToString((id + ":" + TestApps.SECRET).getBytes(StandardCharsets.UTF_8)));
        if (headers.length > 0) builder.headers(headers);
        var response = client.send(builder.method(method,body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        UUID.fromString(response.headers().firstValue("X-Request-Id").orElseThrow());
        assertEquals(expected,response.statusCode(),method + " " + path + " " + response.body());
        return response;
    }

    @Autowired io.restfs.support.ResourcePolicies policies;

    private void policy(String key, String settings) {
        db.update("DELETE FROM resource_policy WHERE scope_key=?",key);
        db.update("INSERT INTO resource_policy(scope_key,settings) VALUES (?,?)",key,settings);
        // Reload through the same snapshot path used by the scheduler.
        policies.refresh();
    }

    @Test void isolatedDavPermissionsAndDiskGuard() throws Exception {
        mode("READ_WRITE");
        String key = "app:" + id;
        policy(key, """
            {"davScope":"APP","denyDelete":true,"denyMove":true,"denyOverwrite":true,"denyCopy":true}
            """);
        String path = "default/report.txt";
        call(201,"PUT",path,"hello");
        call(403,"PUT",path,"other");
        call(403,"DELETE",path,null);
        call(403,"MOVE",path,null,"Destination",url("default/other"));
        call(403,"COPY",path,null,"Destination",url("default/other"));
        assertEquals("hello",call(200,"GET",path,null).body());
        assertFalse(call(207,"PROPFIND","default/",null,"Depth","1").body().contains("dav-" + id));
        policy(key,"{}");
        String real = "default/dav-" + id + "/report.txt";
        assertEquals("hello",call(200,"GET",real,null).body());
        try {
            policy("node","{\"freeMiB\":8796093022207}");
            call(507,"PUT",real,"other");
            assertEquals("hello",call(200,"GET",real,null).body());
            call(204,"DELETE",real,null);
        } finally { policy("node","{}"); }
        policy(key,"{\"rps\":1}");
        call(200,"OPTIONS","",null);
        assertEquals("1",call(429,"OPTIONS","",null).headers().firstValue("Retry-After").orElseThrow());
    }

    @Test void authenticationLogDistinguishesChallengeFromRejectedCredentials() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("io.restfs.access.dav");
        var old = logger.getLevel();
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        try {
            call(401, "PROPFIND", "", null);
            call(401, "PROPFIND", "", null, "Authorization", "Basic invalid!");
            for (var pair : List.of("no-separator", ":test-password", "test-user:", "test-user:test-password")) {
                String encoded = Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
                var rejected = call(401, "PROPFIND", "", null, "Authorization", "Basic " + encoded);
                assertEquals("Basic realm=\"RestFS WebDAV\"", rejected.headers().firstValue("WWW-Authenticate").orElseThrow());
                assertTrue(rejected.body().isEmpty());
            }
            call(401, "PROPFIND", "", null, "Authorization", "Bearer private-token");
            id = "unknown-app";
            call(401, "PROPFIND", "", null);
            mode("OFF");
            call(403, "OPTIONS", "", null);
            mode("READ_ONLY");
            call(403, "PUT", dir, "secret-body");
            call(207, "PROPFIND", "", null, "Depth","1");
            var lines = events.list.stream().map(e -> e.getFormattedMessage()).toList();
            assertEquals(11, lines.size());
            String output = String.join(" ", lines);
            for (var expected : List.of("outcome=challenge", "reason=basic_invalid_base64", "reason=unsupported_scheme",
                    "reason=basic_missing_separator", "reason=basic_invalid_username", "reason=basic_empty_password",
                    "reason=basic_secret_too_short",
                    "reason=credentials_rejected", "reason=dav_disabled", "reason=read_only", "outcome=success"))
                assertTrue(output.contains(expected), expected);
            for (var sensitive : List.of(TestApps.SECRET, id, dir, "invalid!", "unknown-app", "private-token",
                    "secret-body", "test-user", "test-password", "no-separator"))
                assertFalse(output.contains(sensitive));
        } finally {
            logger.detachAppender(events);
            logger.setLevel(old);
            events.stop();
        }
    }

    @Test void invalidSecretsOnlyExposeCategoriesInServerLogs() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("io.restfs.access.dav");
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var cases = Map.of(
                    "whitespace", TestApps.SECRET + " ",
                    "non_ascii_or_control", "\u200b" + TestApps.SECRET,
                    "padding", TestApps.SECRET + "=",
                    "invalid_characters", "!" + TestApps.SECRET,
                    "too_short", TestApps.SECRET.substring(0, 32),
                    "too_long", TestApps.SECRET + "A",
                    "noncanonical", "A".repeat(42) + "B");
            for (var entry : cases.entrySet()) {
                String encoded = Base64.getEncoder().encodeToString(
                        ("test-user:" + entry.getValue()).getBytes(StandardCharsets.UTF_8));
                var response = call(401, "PROPFIND", "", null, "Authorization", "Basic " + encoded);
                assertTrue(response.body().isEmpty());
                String line = events.list.getLast().getFormattedMessage();
                assertTrue(line.contains("reason=basic_secret_" + entry.getKey()));
                assertFalse(line.contains(entry.getValue()));
                assertFalse(line.contains(encoded));
                assertFalse(line.contains("test-user"));
            }
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test void modesAndDiscovery() throws Exception {
        assertEquals("1",call(401,"OPTIONS","",null).headers().firstValue("DAV").orElseThrow());
        mode("OFF");
        call(403,"OPTIONS","",null);
        mode("READ_ONLY");
        var opts = call(200,"OPTIONS","",null);
        assertEquals("1",opts.headers().firstValue("DAV").orElseThrow());
        assertFalse(opts.headers().firstValue("Allow").orElseThrow().contains("PUT"));
        var listing = call(207,"PROPFIND","",null,"Depth","1").body();
        assertTrue(listing.contains("/dav/default/") && listing.contains("/dav/local-atlas/"));
        for (String method : List.of("PROPPATCH","COPY","MOVE","MKCOL","PUT","DELETE"))
            call(403,method,dir,"bad");
        call(403,"PROPFIND","",null);
        call(404,"GET","unknown/a",null);
        call(400,"PROPFIND","default/abc%252Fxyz",null,"Depth","0");
        call(400,"PROPFIND","default/","<!DOCTYPE x><propfind/>","Depth","0");
        call(501,"LOCK","default/x",null);
    }

    @Test void physicalFilesAndConditions() throws Exception {
        mode("READ_WRITE");
        String file = dir + "/%E7%94%B5%E5%BD%B1%20a+b.txt";
        call(403,"DELETE","default/",null);
        call(201,"MKCOL",dir,null);
        call(201,"PUT",file,"12345678");
        call(413,"PUT",file,"123456789");
        call(412,"PUT",file,"old","If-None-Match","*");
        assertEquals("12345678",call(200,"GET",file+"?redirect=manual",null).body());
        assertEquals("8",call(200,"HEAD",file,null).headers().firstValue("Content-Length").orElseThrow());
        assertEquals("345",call(206,"GET",file,null,"Range","bytes=2-4").body());
        assertEquals("78",call(206,"GET",file,null,"Range","bytes=-2").body());
        call(416,"GET",file,null,"Range","bytes=8-");
        call(204,"PUT",file,"new");
        assertTrue(call(207,"PROPFIND",dir+"/",null,"Depth","1").body().contains(file));
        call(201,"PUT",dir+"/empty",null);
        call(416,"GET",dir+"/empty",null,"Range","bytes=0-");
        call(204,"DELETE",dir,null);
        call(404,"GET",file,null);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM file_object WHERE app_id=?",Integer.class,id));
    }

    @Test void rangedPutAfterPlaceholderSupportsRetryAndReadback() throws Exception {
        mode("READ_WRITE");
        call(201,"PUT",dir,null);
        call(204,"PUT",dir,"abc","Content-Range","bytes 0-2/8");
        call(204,"PUT",dir,"def","Content-Range","bytes 3-5/8");
        call(204,"PUT",dir,"abc","Content-Range","bytes 0-2/8");
        call(204,"PUT",dir,"gh","Content-Range","bytes 6-7/8");
        assertEquals("abcdefgh",call(200,"GET",dir,null).body());
        call(204,"PUT",dir,"XY","Content-Range","bytes 2-3/*");
        assertEquals("abXYefgh",call(200,"GET",dir,null).body());
        assertEquals("XYe",call(206,"GET",dir,null,"Range","bytes=2-4").body());
        call(204,"PUT",dir,"new","Content-Range","bytes 0-2/3");
        assertEquals("new",call(200,"GET",dir,null).body());
        call(204,"DELETE",dir,null);
    }

    @Test void rejectedRangesPreservePreviousContent() throws Exception {
        mode("READ_WRITE");
        call(201,"PUT",dir,"abc");
        for (String range : List.of("bytes 3-1/4","bytes 0-2/2","bytes 0-2/4","bytes 0-0/4,1-1/4",
                "items 0-0/1", "bytes 0-999999999999999999999999/*"))
            call(400,"PUT",dir,"x","Content-Range",range);
        call(409,"PUT",dir,"x","Content-Range","bytes 4-4/5");
        call(413,"PUT",dir,"x","Content-Range","bytes 0-0/9");
        call(413,"PUT",dir,"x","Content-Range","bytes 8-8/*");
        call(412,"PUT",dir,"x","Content-Range","bytes 1-1/3","If-None-Match","*");
        for (var body : List.of("x","xyz")) {
            var request = HttpRequest.newBuilder(URI.create(url(dir))).header("Authorization","Basic " +
                    Base64.getEncoder().encodeToString((id + ":" + TestApps.SECRET).getBytes(StandardCharsets.UTF_8)))
                    .header("Content-Range","bytes 1-2/*")
                    .PUT(HttpRequest.BodyPublishers.ofInputStream(() ->
                            new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))).build();
            assertEquals(400,client.send(request,HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertEquals("abc",call(200,"GET",dir,null).body());
        call(204,"DELETE",dir,null);
    }

    @Test void chunkedPutEnforcesLimitBeforeReplacing() throws Exception {
        mode("READ_WRITE");
        call(201,"PUT",dir,"original");
        var request = HttpRequest.newBuilder(URI.create(url(dir))).header("Authorization","Basic " +
                Base64.getEncoder().encodeToString((id + ":" + TestApps.SECRET).getBytes(StandardCharsets.UTF_8)));
        for (String body : List.of("too-large", "small")) {
            var publisher = HttpRequest.BodyPublishers.ofInputStream(() ->
                    new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            assertEquals(body.length() > 8 ? 413 : 204,
                    client.send(request.PUT(publisher).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(body.length() > 8 ? "original" : body, call(200,"GET",dir,null).body());
        }
        call(204,"DELETE",dir,null);
    }

    @Test void propertyUpdates() throws Exception {
        mode("READ_WRITE");
        call(201,"MKCOL",dir,null);
        assertTrue(call(200,"OPTIONS",dir,null).headers().firstValue("Allow").orElseThrow().contains("PROPPATCH"));
        String start = "<propertyupdate xmlns='DAV:' xmlns:t='urn:test'>";
        String end = "</propertyupdate>";
        String remove = "<remove><prop><t:label/></prop></remove>";
        String set = "<set><prop><getcontentlength>99</getcontentlength></prop></set>";
        call(400,"PROPPATCH",dir,start+end);
        assertTrue(call(207,"PROPPATCH",dir,start+remove+end).body().contains("200 OK"));
        for (String mixed : List.of(set+remove,remove+set)) {
            String result = call(207,"PROPPATCH",dir,start+mixed+end).body();
            assertTrue(result.contains("424 Failed Dependency") && result.contains("cannot-modify-protected-property"));
            assertFalse(result.contains("200 OK"));
        }
        assertTrue(call(207,"PROPFIND",dir,"<propfind xmlns='DAV:'><prop><label xmlns='urn:test'/></prop></propfind>",
                "Depth","0").body().contains("404 Not Found"));
        call(204,"DELETE",dir,null);
    }

    @Test void externalFolderSpansMultiplePages() throws Exception {
        mode("READ_WRITE");
        var folder = java.nio.file.Path.of("target/dav-tests/restfs",dir.substring("default/".length()));
        java.nio.file.Files.createDirectories(folder);
        for (int i = 0; i < 270; i++) java.nio.file.Files.writeString(folder.resolve("file-" + i),"hello");
        mode("READ_ONLY");
        var result = call(207,"PROPFIND",dir+"/",null,"Depth","1");
        var document = javax.xml.parsers.DocumentBuilderFactory.newDefaultNSInstance()
                .newDocumentBuilder().parse(new java.io.ByteArrayInputStream(result.body().getBytes(StandardCharsets.UTF_8)));
        assertEquals(271,document.getElementsByTagNameNS("DAV:", "response").getLength());
        assertEquals("hello",call(200,"GET",dir+"/file-269",null).body());
        call(403,"DELETE",dir,null);
        mode("READ_WRITE");
        call(204,"DELETE",dir,null);
        assertFalse(java.nio.file.Files.exists(folder));
    }

    @Test void transfers() throws Exception {
        mode("READ_WRITE");
        call(201,"MKCOL",dir,null);
        call(201,"MKCOL",dir+"/src",null);
        call(201,"PUT",dir+"/src/a","content");
        call(403,"MOVE",dir+"/src",null,"Destination",url(dir+"/src/sub"));
        call(403,"COPY",dir+"/src",null,"Destination",url("local-atlas/a"));
        call(403,"COPY",dir+"/src",null,"Destination","https://example.org/dav/default/other");
        call(201,"COPY",dir+"/src",null,"Destination",url(dir+"/dest"),"Depth","0");
        call(404,"GET",dir+"/dest/a",null);
        call(201,"PUT",dir+"/dest/stale","old");
        call(412,"COPY",dir+"/src",null,"Destination",url(dir+"/dest"),"Overwrite","F");
        call(204,"COPY",dir+"/src",null,"Destination",url(dir+"/dest"));
        call(404,"GET",dir+"/dest/stale",null);
        assertFalse(call(207,"PROPFIND",dir,null,"Depth","1").body().contains(".dav-"));
        call(201,"MOVE",dir+"/dest/a",null,"Destination","/dav/"+dir+"/moved");
        assertEquals("content",call(200,"GET",dir+"/moved",null).body());
        call(404,"GET",dir+"/dest/a",null);
        call(201,"MOVE",dir+"/src",null,"Destination",url(dir+"/renamed"));
        call(204,"DELETE",dir,null);
    }
}
