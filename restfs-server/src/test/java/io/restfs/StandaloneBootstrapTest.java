package io.restfs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StandaloneBootstrapTest {

    private static final List<String> MANAGED_PROPS = List.of(
            StandaloneBootstrap.STANDALONE_PROP,
            StandaloneBootstrap.HOME_PROP,
            "RESTFS_DB_TYPE",
            "restfs.db.type",
            "RESTFS_ROOT",
            "RESTFS_SQLITE_PATH",
            "RESTFS_LOG_DIRECTORY",
            "RESTFS_CONSOLE_SECURE_COOKIE",
            "RESTFS_MASTER_KEY",
            "RESTFS_ADMIN_TOKEN",
            "DB_HOST",
            "DB_NAME",
            "DB_USERNAME",
            "DB_PASSWORD",
            "RESTFS_SQL_INIT_MODE",
            "spring.sql.init.mode",
            "server.port",
            "SERVER_PORT",
            "spring.config.additional-location"
    );

    private final String originalTmpDir = System.getProperty("java.io.tmpdir");

    @AfterEach
    void tearDown() {
        for (String prop : MANAGED_PROPS) {
            System.clearProperty(prop);
        }
        System.setProperty("java.io.tmpdir", originalTmpDir);
    }

    @Test
    void skipsWhenStandalonePropertyNotEnabled() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StandaloneBootstrap.Result result = StandaloneBootstrap.prepare(
                new String[]{"--server.port=8080", "--gen-secret"},
                Map.of(),
                new PrintStream(out, true, StandardCharsets.UTF_8)
        );
        assertTrue(result.shouldStart());
        assertArrayEquals(new String[]{"--server.port=8080", "--gen-secret"}, result.filteredArgs());
        assertEquals(null, result.summary());
        assertEquals(0, out.size());
        assertEquals(null, System.getProperty("restfs.db.type"));
    }

    @Test
    void generatesSecretAndExitsWithoutStarting() {
        System.setProperty(StandaloneBootstrap.STANDALONE_PROP, "true");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StandaloneBootstrap.Result result = StandaloneBootstrap.prepare(
                new String[]{"--gen-secret"},
                Map.of(),
                new PrintStream(out, true, StandardCharsets.UTF_8)
        );
        assertFalse(result.shouldStart());
        String secret = out.toString(StandardCharsets.UTF_8).trim();
        assertEquals(43, secret.length());
        assertTrue(secret.matches("^[a-zA-Z0-9_-]{43}$"));
    }

    @Test
    void initializesSqliteDirectoriesAndPersistsSecrets(@TempDir Path tempDir) throws Exception {
        System.setProperty(StandaloneBootstrap.STANDALONE_PROP, "true");
        System.setProperty(StandaloneBootstrap.HOME_PROP, tempDir.toString());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StandaloneBootstrap.Result result = StandaloneBootstrap.prepare(
                new String[]{"--server.port=7379"},
                Map.of(),
                new PrintStream(out, true, StandardCharsets.UTF_8)
        );

        assertTrue(result.shouldStart());
        assertArrayEquals(new String[]{"--server.port=7379"}, result.filteredArgs());
        assertEquals("sqlite", System.getProperty("restfs.db.type"));
        assertEquals("false", System.getProperty("RESTFS_CONSOLE_SECURE_COOKIE"));
        assertTrue(Files.isDirectory(tempDir.resolve("data/objects")));
        assertTrue(Files.isDirectory(tempDir.resolve("data/state")));
        assertTrue(Files.isDirectory(tempDir.resolve("data/tmp")));

        String masterKey = Files.readString(tempDir.resolve("data/state/master-key")).trim();
        String adminToken = Files.readString(tempDir.resolve("data/state/admin-token")).trim();
        assertEquals(masterKey, System.getProperty("RESTFS_MASTER_KEY"));
        assertEquals(adminToken, System.getProperty("RESTFS_ADMIN_TOKEN"));
        assertEquals(43, masterKey.length());
        assertEquals(43, adminToken.length());
        assertEquals(0, out.size());
        var environment = new MockEnvironment()
                .withProperty("local.server.port", "7379")
                .withProperty("server.address", "127.0.0.1")
                .withProperty("file.root", tempDir.resolve("data/objects").toString())
                .withProperty("restfs.db.type", "sqlite")
                .withProperty("jpackage.app-version", "1.2.3");
        result.summary().print(environment, new PrintStream(out));
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("Version       1.2.3"));
        assertTrue(text.contains("Database      SQLite"));
        assertTrue(text.contains("Storage       ./data/objects"));
        assertTrue(text.contains("http://localhost:7379/console/"));
        assertTrue(text.contains("Admin token   ./data/state/admin-token"));
        assertTrue(text.contains("RestFS is ready."));
        assertTrue(text.contains("Press Ctrl+C to stop."));
        assertFalse(text.contains(adminToken) || text.contains(masterKey));
    }

    @Test
    void refusesToRegenerateMasterKeyWhenDatabaseAlreadyExists(@TempDir Path tempDir) throws Exception {
        System.setProperty(StandaloneBootstrap.STANDALONE_PROP, "true");
        System.setProperty(StandaloneBootstrap.HOME_PROP, tempDir.toString());

        Path stateDir = tempDir.resolve("data/state");
        Files.createDirectories(stateDir);
        Files.writeString(stateDir.resolve("restfs.db"), "existing-db", StandardCharsets.UTF_8);

        assertThrows(IllegalStateException.class, () -> StandaloneBootstrap.prepare(
                new String[0],
                Map.of(),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)
        ));
    }

    @Test
    void loadsMysqlSettingsFromEnvFile(@TempDir Path tempDir) throws Exception {
        System.setProperty(StandaloneBootstrap.STANDALONE_PROP, "true");
        System.setProperty(StandaloneBootstrap.HOME_PROP, tempDir.toString());

        Path configDir = tempDir.resolve("config");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("restfs.env"), """
                # MySQL settings
                DB_HOST=127.0.0.1:3306
                DB_PASSWORD='secret#123'
                SERVER_PORT=8765
                RESTFS_MASTER_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
                RESTFS_ADMIN_TOKEN=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB
                RESTFS_SQL_INIT_MODE=never
                """, StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StandaloneBootstrap.Result result = StandaloneBootstrap.prepare(
                new String[0],
                Map.of(),
                new PrintStream(out, true, StandardCharsets.UTF_8)
        );

        assertTrue(result.shouldStart());
        assertEquals("mysql", System.getProperty("restfs.db.type"));
        assertEquals("127.0.0.1:3306", System.getProperty("DB_HOST"));
        assertEquals("secret#123", System.getProperty("DB_PASSWORD"));
        assertEquals("never", System.getProperty("spring.sql.init.mode"));
        assertEquals("8765", System.getProperty("server.port"));
        assertEquals(0, out.size());
        result.summary().print(new MockEnvironment()
                .withProperty("restfs.db.type", "mysql")
                .withProperty("server.address", "::1")
                .withProperty("local.server.port", "8765")
                .withProperty("file.root", tempDir.toString()), new PrintStream(out));
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("MySQL"));
        assertTrue(text.contains("http://[::1]:8765/console/"));
        assertTrue(text.contains("Configured externally"));
        assertFalse(text.contains("admin-token"));
    }

    @Test
    void failsFastOnIncompleteMysqlConfiguration(@TempDir Path tempDir) {
        System.setProperty(StandaloneBootstrap.STANDALONE_PROP, "true");
        System.setProperty(StandaloneBootstrap.HOME_PROP, tempDir.toString());

        assertThrows(IllegalStateException.class, () -> StandaloneBootstrap.prepare(
                new String[0],
                Map.of("DB_HOST", "127.0.0.1:3306"),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)
        ));
    }
}
