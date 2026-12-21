package io.restfs;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.restfs.auth.AppAuthFilter;
import io.restfs.auth.AppTokens;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.HashMap;
import java.util.Map;

import static io.restfs.TestApps.*;
import static io.restfs.auth.AppTokens.Type.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.endpoints.web.exposure.include=health,prometheus", "restfs.metrics-token=probe-only",
        "restfs.cors.enabled=true", "restfs.cors.allowed-origins=http://localhost:5173",
        "restfs.auth.admin-token=" + AuthTests.ADMIN, "restfs.auth.master-key=" + MASTER,
        "spring.datasource.url=jdbc:h2:mem:auth;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        
        "file.bucket=restfs", "file.buckets=atlas", "file.root=target/auth-objects"
})
class AuthTests {
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    MockMvc mvc;
    static final String FILES = "/api/v1/files";
    static final String UPLOADS = "/api/v1/uploads";
    static final String ADMIN = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI";
    static final String APPS = "/api/v1/admin/apps";
    static final String AUTH = "Authorization";

    @BeforeEach
    void setup(@Autowired WebApplicationContext context, @Autowired AppAuthFilter filter) throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
        seed(db, "alpha");
        seed(db, "beta");
    }

    @Test
    void probesArePublicAndScrapeCredentialIsScoped() throws Exception {
        for (String probe : List.of("liveness", "readiness"))
            mvc.perform(get("/actuator/health/" + probe)).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/prometheus").header(AUTH, "Bearer probe-only")).andExpect(status().isOk());
        mvc.perform(get(FILES).header(AUTH, "Bearer probe-only")).andExpect(status().isUnauthorized());
    }

    @Test
    void registerAndUseNewCredentials() throws Exception {
        var response = mvc.perform(post(APPS).header(AUTH, "Bearer " + ADMIN).contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("appName", "Atlas"))))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        var body = json.readTree(response.getContentAsByteArray());
        String appId = body.path("appId").asString();
        String secret = body.path("appSecret").asString();
        assertEquals(22, appId.length());
        assertEquals(43, secret.length());
        var row = db.queryForMap("SELECT * FROM app WHERE app_id=?", appId);
        assertEquals("Atlas", row.get("app_name"));
        assertEquals("CHECK,GRANT,READ,SIGN,UPLOAD", row.get("permissions"));
        assertEquals("restfs", db.queryForObject("SELECT bucket_name FROM app_storage WHERE app_id=?",String.class,appId));
        assertEquals("LOCAL", db.queryForObject("SELECT storage_id FROM app_storage WHERE app_id=?",String.class,appId));
        assertFalse(row.get("secret_ciphertext").toString().contains(secret));
        String auth = "Bearer " + AppTokens.sign(appId, secret, APP, 300, Map.of());
        var id = upload(auth, "registered", "PRIVATE");
        mvc.perform(get(FILES + "/" + id).header(AUTH, auth)).andExpect(status().isOk());
        mvc.perform(delete(FILES + "/" + id).header(AUTH, auth)).andExpect(status().isForbidden());
    }

    @Test
    void workspaceDefaultRoutesUploadsAndRejectsUnauthorizedBucket() throws Exception {
        var response = mvc.perform(post(APPS).header(AUTH,"Bearer "+ADMIN).contentType("application/json").content("""
                {"appName":"photos","locations":[{"storageId":"LOCAL","bucket":"atlas","name":"Photos"}]}
                """)).andExpect(status().isCreated()).andReturn().getResponse();
        var body = json.readTree(response.getContentAsByteArray());
        String auth = "Bearer " + AppTokens.sign(body.path("appId").asString(),body.path("appSecret").asString(),APP,300,Map.of());
        String id = upload(auth, "default", "PRIVATE");
        assertEquals("atlas",db.queryForObject("SELECT bucket_name FROM file_object WHERE file_id=?",String.class,id));
        mvc.perform(multipart(FILES).file(new MockMultipartFile("file","bad.txt","text/plain","bad".getBytes()))
                .param("bucket","restfs").header(AUTH,auth)).andExpect(status().isForbidden());
    }

    @Test
    void adminCredentialsAreScopedAndRegistrationValidatesPolicy() throws Exception {
        mvc.perform(post(APPS)).andExpect(status().isUnauthorized());
        for (String auth : new String[]{bearer("alpha"), "Bearer " + MASTER, "Bearer invalid"}) {
            mvc.perform(post(APPS).header(AUTH, auth)).andExpect(status().isUnauthorized());
        }
        String admin = "Bearer " + ADMIN;
        mvc.perform(get("/api/v1/storages").header(AUTH, admin)).andExpect(status().isUnauthorized());
        for (var field : java.util.List.of(Map.of("permissions", new String[]{"SIGN"}),
                Map.of("locations",List.of(Map.of("storageId","LOCAL","bucket","unknown","name","bad"))),
                Map.of("locations",List.of(Map.of("storageId","S3","bucket","restfs","name","bad"))),
                Map.of("maxSize", 0), Map.of("permissions", new String[]{}))) {
            var input = new HashMap<String, Object>(field);
            input.put("appName", "invalid");
            mvc.perform(post(APPS).header(AUTH, admin).contentType("application/json")
                    .content(json.writeValueAsBytes(input))).andExpect(status().isBadRequest());
        }
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM app WHERE app_name='invalid'", Integer.class));
        mvc.perform(post(APPS).header(AUTH, admin).contentType("application/json").content("""
                {"appName":"restricted","permissions":["UPLOAD","GRANT"],"locations":[{"storageId":"LOCAL","bucket":"atlas","name":"docs"}],"maxSize":123}
                """)).andExpect(status().isCreated());
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM app WHERE app_name='restricted' AND permissions='GRANT,UPLOAD'
                AND max_size=123 AND app_id IN (SELECT app_id FROM app_storage WHERE bucket_name='atlas')
                """, Integer.class));
    }

    @Test
    void preflightRunsBeforeAuthWithoutExposingAdministration(
            @org.springframework.boot.test.web.server.LocalServerPort int port) throws Exception {
        var url = "http://127.0.0.1:" + port;
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            for (var path : new String[]{FILES, UPLOADS + "/id/parts/1", APPS}) {
                for (var origin : new String[]{"http://localhost:5173", "https://other.invalid"}) {
                    var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url + path))
                            .method("OPTIONS", java.net.http.HttpRequest.BodyPublishers.noBody())
                            .header("Origin", origin).header("Access-Control-Request-Method", "PUT")
                            .header("Access-Control-Request-Headers", "authorization,x-part-sha256").build();
                    var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.discarding());
                    boolean allowed = !path.equals(APPS) && origin.equals("http://localhost:5173");
                    assertEquals(allowed, response.statusCode() == 200);
                    assertEquals(allowed ? origin : "", response.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
                }
            }
        }
    }

    @Test
    void consoleSessionIsSeparateFromApplicationTokens() throws Exception {
        final String admin = "/api/v1/admin";
        mvc.perform(get(admin + "/files")).andExpect(status().isUnauthorized());
        mvc.perform(get(admin + "/apps").header(AUTH,bearer("alpha"))).andExpect(status().isForbidden());
        var result = mvc.perform(post(admin + "/auth/login").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("token", ADMIN))))
                .andExpect(status().isOk()).andReturn().getResponse();
        var cookie = result.getCookie("restfs_console");
        assertTrue(cookie.isHttpOnly());
        String csrf = json.readTree(result.getContentAsByteArray()).path("csrf").asString();
        mvc.perform(post(admin + "/auth/logout").cookie(cookie)).andExpect(status().isForbidden());
        for (String path : List.of("/apps","/files","/uploads","/overview","/metrics","/buckets","/storages")) {
            mvc.perform(get(admin + path).cookie(cookie)).andExpect(status().isOk());
        }
        mvc.perform(post(admin + "/auth/logout").cookie(cookie).header("X-RestFS-CSRF",csrf))
                .andExpect(status().isOk());
    }

    @Test
    void directoryUploadResumesByVerifiedContentAndCreatesFolders() throws Exception {
        var login = mvc.perform(post("/api/v1/admin/auth/login").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("token", ADMIN)))).andReturn().getResponse();
        var cookie = login.getCookie("restfs_console");
        String csrf = json.readTree(login.getContentAsByteArray()).path("csrf").asString();
        String folder = "import/" + java.util.UUID.randomUUID();
        var file = java.nio.file.Path.of("target/auth-objects/restfs", folder, "原图.jpg");
        for (int offset : List.of(0,0,3)) {
            var req = put("/api/v1/admin/storages/LOCAL/objects").cookie(cookie).header("X-RestFS-CSRF",csrf)
                    .param("bucket","restfs").param("path",folder).param("parents","true").param("name","原图.jpg")
                    .param("checksum",org.apache.commons.codec.digest.DigestUtils.sha256Hex("abcdef"))
                    .param("total","6").param("offset",String.valueOf(offset)).content(offset == 0 ? "abc" : "def");
            if (offset == 0) {
                mvc.perform(req).andExpect(status().isAccepted()).andExpect(header().string("Upload-Offset","3"));
                assertFalse(java.nio.file.Files.exists(file));
            } else mvc.perform(req).andExpect(status().isCreated());
        }
        assertEquals("abcdef",java.nio.file.Files.readString(file));
        java.nio.file.Files.delete(file);
    }

    @Test
    void explorerCreatesOnlyNewFilesInSelectedDirectory() throws Exception {
        var login = mvc.perform(post("/api/v1/admin/auth/login").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("token", ADMIN)))).andReturn().getResponse();
        var cookie = login.getCookie("restfs_console");
        String csrf = json.readTree(login.getContentAsByteArray()).path("csrf").asString();
        String url = "/api/v1/admin/storages/LOCAL/objects";
        var dir = java.nio.file.Files.createDirectories(java.nio.file.Path.of("target/auth-objects/restfs/photos"));
        String name = "523afd3e0874468d91e11d3180aebb19.png";
        var before = db.queryForObject("SELECT count(*) FROM file_object", Long.class);
        for (String invalid : List.of("../escape", "sub/file", "a".repeat(32)+".png.thumb-128.jpg", "test.upload")) {
            mvc.perform(put(url).cookie(cookie).header("X-RestFS-CSRF",csrf).param("bucket","restfs")
                    .param("name", invalid).content("a")).andExpect(status().isBadRequest());
        }
        mvc.perform(put(url).cookie(cookie).header("X-RestFS-CSRF",csrf).param("bucket","restfs")
                .param("path","photos").param("name",name).content("first")).andExpect(status().isCreated());
        mvc.perform(put(url).cookie(cookie).header("X-RestFS-CSRF",csrf).param("bucket","restfs")
                .param("path","photos").param("name",name).content("new")).andExpect(status().isConflict());
        assertEquals("first",java.nio.file.Files.readString(dir.resolve(name)));
        assertEquals(before,db.queryForObject("SELECT count(*) FROM file_object", Long.class));
        mvc.perform(get(url).cookie(cookie).param("bucket","restfs").param("path","photos"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[?(@.name == '" + name + "')].reserved")
                        .value(org.hamcrest.Matchers.contains(false)));
        mvc.perform(delete(url).cookie(cookie).header("X-RestFS-CSRF",csrf)
                .param("bucket","restfs").param("path","photos/"+name).param("size","5"))
                .andExpect(status().isOk());
        assertFalse(java.nio.file.Files.exists(dir.resolve(name)));
    }

    @Test
    void explorerResolvesPhysicalNamesAndStreamsMediaRanges() throws Exception {
        String base = "/api/v1/admin/storages/LOCAL/objects";
        var login = mvc.perform(post("/api/v1/admin/auth/login").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("token", ADMIN)))).andReturn().getResponse();
        var cookie = login.getCookie("restfs_console");
        var upload = mvc.perform(multipart(FILES).file(new MockMultipartFile("file","movie.mp4","video/mp4",
                        "0123456789".getBytes())).header(AUTH, bearer("alpha")))
                .andExpect(status().isCreated()).andReturn().getResponse();
        String id = json.readTree(upload.getContentAsByteArray()).path("id").asString();
        String key = db.queryForObject("SELECT object_key FROM file_object WHERE file_id=?",String.class,id);
        assertTrue(key.endsWith(".mp4"));
        String folder = key.substring(0,2) + "/" + key.substring(2,4);
        var listing = mvc.perform(get(base).cookie(cookie).param("bucket","restfs").param("path",folder))
                .andExpect(status().isOk()).andReturn().getResponse();
        var items = json.readTree(listing.getContentAsByteArray()).path("items");
        var movie = items.valueStream().filter(item -> key.equals(item.path("name").asString())).findFirst().orElseThrow();
        assertEquals("movie.mp4", movie.path("filename").asString());
        assertEquals("video/mp4", movie.path("contentType").asString());
        var response = mvc.perform(get(base + "/content").cookie(cookie).param("bucket","restfs")
                        .param("path",folder+"/"+key).header("Range","bytes=2-5"))
                .andExpect(request().asyncStarted()).andReturn();
        assertEquals(java.time.Duration.ofHours(2).toMillis(), response.getRequest().getAsyncContext().getTimeout());
        mvc.perform(asyncDispatch(response)).andExpect(status().isPartialContent())
                .andExpect(content().contentType("video/mp4")).andExpect(header().doesNotExist("Content-Disposition"))
                .andExpect(content().string("2345"));
        var root = java.nio.file.Path.of("target/auth-objects/restfs");
        var png = root.resolve(folder).resolve("no-extension");
        java.nio.file.Files.write(png, new byte[]{(byte)137,80,78,71,13,10,26,10,0});
        mvc.perform(head(base+"/content").cookie(cookie).param("bucket","restfs").param("path",folder+"/no-extension"))
                .andExpect(status().isOk()).andExpect(content().contentType("image/png"));
        mvc.perform(head(base+"/content").cookie(cookie).param("bucket","restfs").param("path",folder+"/"+key)
                        .param("download","true")).andExpect(header().exists("Content-Disposition"));
        String csrf = json.readTree(login.getContentAsByteArray()).path("csrf").asString();
        for (String target : List.of(folder, folder + "/" + key, folder + "/no-extension")) {
            mvc.perform(delete(base).cookie(cookie).header("X-RestFS-CSRF",csrf)
                    .param("bucket","restfs").param("path",target).param("size","10"))
                    .andExpect(status().isConflict());
        }
        mvc.perform(delete(base).cookie(cookie).header("X-RestFS-CSRF",csrf)
                .param("bucket","restfs").param("path",folder+"/no-extension").param("size","9"))
                .andExpect(status().isOk());
        assertFalse(java.nio.file.Files.exists(png));
        mvc.perform(delete("/api/v1/admin/files/"+id).cookie(cookie).header("X-RestFS-CSRF",csrf))
                .andExpect(status().isOk());
        assertFalse(java.nio.file.Files.exists(root.resolve(folder).resolve(key)));
    }

    @Test
    void dynamicStorageLifecycleAndReadOnlyImport() throws Exception {
        String base = "/api/v1/admin/storages";
        var login = mvc.perform(post("/api/v1/admin/auth/login").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("token", ADMIN)))).andReturn().getResponse();
        var cookie = login.getCookie("restfs_console");
        String csrf = json.readTree(login.getContentAsByteArray()).path("csrf").asString();
        String body = """
                {"storageId":"archive","name":"Archive","type":"LOCAL","config":{"buckets":["archive"]}}
                """;
        mvc.perform(post(base).cookie(cookie).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post(base).cookie(cookie).header("X-RestFS-CSRF",csrf).contentType("application/json").content(body))
                .andExpect(status().isOk());
        mvc.perform(post(base).cookie(cookie).header("X-RestFS-CSRF",csrf).contentType("application/json").content(body))
                .andExpect(status().isConflict());
        mvc.perform(get(base).cookie(cookie)).andExpect(jsonPath("$[1].storageId").value("archive"));
        mvc.perform(multipart(FILES).file(data()).param("storageId","archive").header(AUTH,bearer("alpha")))
                .andExpect(status().isForbidden());
        for (String op : List.of("archive/default?version=1", "LOCAL/default?version=1",
                "archive/disable?version=1","archive/enable?version=2","archive/disable?version=3","archive/delete?version=4"))
            mvc.perform(post(base+"/"+op).cookie(cookie).header("X-RestFS-CSRF",csrf)).andExpect(status().isOk());
        var source = java.nio.file.Path.of("target/auth-objects/restfs/523afd3e0874468d91e11d3180aebb19.txt");
        java.nio.file.Files.createDirectories(source.getParent());
        java.nio.file.Files.writeString(source, "existing");
        String objects = base + "/LOCAL/objects";
        mvc.perform(get(objects).cookie(cookie).param("bucket","restfs").param("path","../"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(objects).cookie(cookie).param("bucket","restfs")).andExpect(status().isOk());
        var request = Map.of("bucket","restfs","path","523afd3e0874468d91e11d3180aebb19.txt","appId","alpha");
        var result = mvc.perform(post(objects+"/import").cookie(cookie).header("X-RestFS-CSRF",csrf)
                        .contentType("application/json").content(json.writeValueAsBytes(request)))
                .andExpect(status().isOk()).andReturn().getResponse();
        String id = json.readTree(result.getContentAsByteArray()).path("fileId").asString();
        mvc.perform(post(objects+"/import").cookie(cookie).header("X-RestFS-CSRF",csrf)
                .contentType("application/json").content(json.writeValueAsBytes(request))).andExpect(status().isConflict());
        mvc.perform(delete(objects).cookie(cookie).header("X-RestFS-CSRF",csrf)
                .param("bucket","restfs").param("path","523afd3e0874468d91e11d3180aebb19.txt").param("size","8"))
                .andExpect(status().isConflict());
        var pending = mvc.perform(get(FILES+"/"+id+"/content").header(AUTH,bearer("alpha")))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(pending)).andExpect(content().string("existing"));
        mvc.perform(delete(FILES+"/"+id).header(AUTH,bearer("alpha"))).andExpect(status().is2xxSuccessful());
        assertEquals("existing", java.nio.file.Files.readString(source));
    }

    private String grant(String key, String mode, String subject, String id) {
        var claims = new HashMap<String, Object>();
        claims.put("sub", subject);
        claims.put("jti", key);
        claims.put("mode", mode);
        claims.put("storageId", "LOCAL");
        claims.put("bucket", "restfs");
        claims.put("maxSize", 3);
        if (id != null) claims.put("uploadId", id);
        return "Bearer " + AppTokens.sign("alpha", SECRET, UPLOAD, 300, claims);
    }

    private String upload(String auth, String key, String visibility) throws Exception {
        var response = mvc.perform(multipart(FILES).file(data())
                .param("visibility", visibility).header(AUTH, auth).header("Idempotency-Key", key)).andExpect(status().isCreated()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("id").asString();
    }

    @Test
    void rejectsExpiredWrongAudienceAndOverlongTokens() throws Exception {
        var now = java.time.Instant.now();
        for (int seconds : new int[]{-5, 7200, 60}) {
            var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("alpha")
                    .type(JOSEObjectType.JWT).build(), new JWTClaimsSet.Builder()
                    .issuer("alpha").audience(seconds == 60 ? "restfs-upload" : "restfs-api")
                    .claim("type", "APP").issueTime(java.util.Date.from(now.minusSeconds(10)))
                    .expirationTime(java.util.Date.from(now.plusSeconds(seconds))).build());
            token.sign(new MACSigner(java.util.Base64.getUrlDecoder().decode(SECRET)));
            mvc.perform(get("/api/v1/storages").header(AUTH, "Bearer " + token.serialize()))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void rejectsInvalidAndDisabledCredentials() throws Exception {
        mvc.perform(get(FILES + "/x")).andExpect(status().isUnauthorized());
        mvc.perform(get(FILES + "/x").header(AUTH, bearer("alpha") + "x")).andExpect(status().isUnauthorized());
        mvc.perform(get(FILES + "/x").header(AUTH, "Bearer " + AppTokens.sign("alpha", MASTER, APP, 60, Map.of())))
                .andExpect(status().isUnauthorized());
        seed(db, "off");
        db.update("UPDATE app SET status='DISABLED' WHERE app_id='off'");
        mvc.perform(get(FILES + "/x").header(AUTH, bearer("off"))).andExpect(status().isUnauthorized());
        seed(db, "reader");
        db.update("UPDATE app SET permissions='READ' WHERE app_id='reader'");
        mvc.perform(delete(FILES + "/x").header(AUTH, bearer("reader"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/signed/" + bearer("alpha").substring(7))).andExpect(status().isForbidden());
    }

    @Test
    void isolatesAppsAndAllowsExplicitPublicReads() throws Exception {
        String id = upload(bearer("alpha"), "same", "PRIVATE");
        String path = FILES + "/" + id;
        mvc.perform(get(path + "/content")).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header(AUTH, bearer("beta"))).andExpect(status().isNotFound());
        mvc.perform(delete(path).header(AUTH, bearer("beta"))).andExpect(status().isNotFound());
        mvc.perform(get(path).header(AUTH, bearer("alpha"))).andExpect(status().isOk());
        mvc.perform(post(FILES + "/check").contentType("application/json").header(AUTH, bearer("beta"))
                .content(json.writeValueAsBytes(Map.of("size", 3, "checksum", org.apache.commons.codec.digest.DigestUtils.sha256Hex("abc")))))
                .andExpect(jsonPath("$.found").value(false));
        String other = upload(bearer("beta"), "same", "PUBLIC");
        assertNotEquals(id, other);
        mvc.perform(head(FILES + "/" + other + "/content")).andExpect(status().isOk());
        mvc.perform(get(FILES + "/" + other)).andExpect(status().isUnauthorized());
        String link = AppTokens.sign("alpha", SECRET, DOWNLOAD, 60, Map.of("sub", id, "scope", "*"));
        mvc.perform(head("/api/v1/signed/" + link)).andExpect(status().isOk());
        mvc.perform(get(path).header(AUTH, "Bearer " + link)).andExpect(status().isForbidden());
    }

    @Test
    void directUploadIsLimitedAndCannotReplayAfterDeletion() throws Exception {
        String token = grant("one", "SIMPLE", "user", null);
        mvc.perform(multipart(FILES).file(data()).param("bucket", "atlas").header(AUTH, token)).andExpect(status().isForbidden());
        mvc.perform(multipart(FILES).file(data()).param("visibility", "PUBLIC").header(AUTH, token)).andExpect(status().isForbidden());
        mvc.perform(multipart(FILES).file(new MockMultipartFile("file","a","text/plain", new byte[4]))
                .header(AUTH, token)).andExpect(status().isForbidden());
        String id = upload(token, "first", "PRIVATE");
        assertEquals(id, upload(token, "second", "PRIVATE"));
        mvc.perform(get(FILES + "/" + id).header(AUTH, token)).andExpect(status().isForbidden());
        mvc.perform(delete(FILES + "/" + id).header(AUTH, bearer("alpha"))).andExpect(status().isNoContent());
        mvc.perform(multipart(FILES).file(data()).header(AUTH, token)).andExpect(status().isConflict());
    }

    private MockMultipartFile data() {
        return new MockMultipartFile("file", "a", "text/plain", "abc".getBytes());
    }

    @Test
    void cachedPartsAndRenewalStayBoundToGrant() throws Exception {
        mvc.perform(post(UPLOADS).header(AUTH, grant("bad", "SIMPLE", "user", null)))
                .andExpect(status().isForbidden());
        String token = grant("multi", "MULTIPART", "user", null);
        String body = json.writeValueAsString(Map.of("filename", "a", "totalSize", 3, "partSize", 3));
        var result = mvc.perform(post(UPLOADS).header(AUTH, token).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andReturn();
        mvc.perform(post(UPLOADS).header(AUTH, token).contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.uploadId")
                        .value(json.readTree(result.getResponse().getContentAsByteArray()).path("uploadId").asString()));
        String id = json.readTree(result.getResponse().getContentAsByteArray()).path("uploadId").asString();
        String path = UPLOADS + "/" + id;
        for (String wrong : new String[]{bearer("beta"), grant("multi","MULTIPART","other",null),
                grant("other","MULTIPART","user",null)}) {
            mvc.perform(multipart(HttpMethod.PUT, path + "/parts/1").file(data()).header(AUTH, wrong))
                    .andExpect(status().isNotFound());
            mvc.perform(get(path).header(AUTH, wrong)).andExpect(status().isNotFound());
        }
        String renewed = grant("multi", "MULTIPART", "user", id);
        mvc.perform(post(UPLOADS).header(AUTH, renewed).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(multipart(HttpMethod.PUT, path + "/parts/1").file(data()).header(AUTH, renewed))
                .andExpect(status().isOk());
        for (int i = 0; i < 100; i++) {
            var progress = mvc.perform(get(path).header(AUTH, renewed)).andExpect(status().isOk()).andReturn();
            var file = json.readTree(progress.getResponse().getContentAsByteArray()).path("file");
            if (file.isObject()) {
                mvc.perform(get(FILES + "/" + file.path("id").asString()).header(AUTH, bearer("alpha")))
                        .andExpect(status().isOk());
                return;
            }
            Thread.sleep(30);
        }
        fail("Merge did not finish");
    }
}
