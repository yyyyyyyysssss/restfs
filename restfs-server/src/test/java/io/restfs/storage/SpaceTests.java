package io.restfs.storage;

import io.restfs.api.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SpaceTests {
    private final ObjectMapper json = new ObjectMapper();

    private StorageFactory.Settings mapped(String name) {
        return json.convertValue(Map.of("buckets", List.of("photos"),
                "folders", Map.of("photos", name)), StorageFactory.Settings.class);
    }

    @Test void mapsBothExistingAndManagedFiles(@TempDir Path base) throws Exception {
        var factory = new StorageFactory(base.toString(), "");
        var dir = Files.createDirectories(base.resolve("家庭 相册"));
        Files.writeString(dir.resolve("a.txt"), "a");
        var settings = mapped("家庭 相册");
        assertEquals("家庭 相册", settings.masked().folder("photos"));
        try (var local = factory.create("LOCAL", StorageType.LOCAL, settings)) {
            assertEquals("a.txt", local.browse("photos", "", null).items().getFirst().name());
            var key = new ObjectKey("photos", "a".repeat(32));
            local.upload(key, "text/plain", () -> new ByteArrayInputStream(new byte[]{1}), 1);
            assertTrue(Files.exists(dir.resolve("aa/aa").resolve(key.key())));
            assertFalse(Files.exists(base.resolve("photos")));
        }
    }

    @Test void protectsSystemRootAndValidatesMappings(@TempDir Path base) throws Exception {
        var factory = new StorageFactory(base.toString(), "");
        for (String name : List.of("", ".instances", "..", "x/y", "C:", "foo.")) {
            assertThrows(ApiException.class, () -> factory.create("LOCAL", StorageType.LOCAL, mapped(name)));
        }
        mapped("").validateFolders("nas", StorageType.SFTP);
        assertThrows(ApiException.class, () -> mapped("folder").validateFolders("s3", StorageType.S3));
        var root = Files.createDirectories(base.resolve(".instances/nas"));
        Files.writeString(root.resolve("first"), "a");
        try (var local = factory.create("nas", StorageType.LOCAL, mapped(""))) {
            assertEquals("first", local.browse("photos", "", null).items().getFirst().name());
        }
    }
}
