package io.restfs.storage;

import io.restfs.api.ApiException;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StorageEditTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void credentialsStayWithTheirDestination() {
        var saved = json.convertValue(Map.of("endpoint", "https://old", "accessKey", "key",
                "secretKey", "secret", "sessionToken", "token"), StorageFactory.Settings.class);
        var edit = json.convertValue(Map.of("endpoint", "https://old", "region", "new", "pathStyle", true),
                StorageFactory.Settings.class);
        assertEquals("secret", edit.merge(StorageType.S3, saved).secretKey());
        var moved = json.convertValue(Map.of("endpoint", "https://new"), StorageFactory.Settings.class);
        assertEquals(moved, moved.merge(StorageType.S3, saved));
        var ssh = json.convertValue(Map.of("host", "nas", "fingerprint", "old", "password", "secret"),
                StorageFactory.Settings.class);
        var rotated = json.convertValue(Map.of("host", "nas", "fingerprint", "new"), StorageFactory.Settings.class);
        assertNull(rotated.merge(StorageType.SFTP, ssh).password());
    }

    @Test void physicalLocationsExcludeCredentialsAndDownloadOptions() {
        var data = new java.util.HashMap<String, Object>(Map.of("buckets", List.of("media"), "root", "/",
                "host", "nas", "share", "photos", "endpoint", "https://private"));
        var initial = json.convertValue(data, StorageFactory.Settings.class);
        data.put("password", "new");
        data.put("publicEndpoint", "https://public");
        data.put("downloadMode", "REDIRECT");
        var safe = json.convertValue(data, StorageFactory.Settings.class);
        for (var type : StorageType.values()) assertTrue(initial.sameLocation(type, safe));
        for (String field : List.of("username", "domain")) {
            data.put(field, "other");
            assertFalse(initial.sameLocation(StorageType.SMB, json.convertValue(data, StorageFactory.Settings.class)));
            data.remove(field);
        }
        data.put("share", "other");
        assertFalse(initial.sameLocation(StorageType.SMB, json.convertValue(data, StorageFactory.Settings.class)));
        data.put("endpoint", "https://other");
        assertFalse(initial.sameLocation(StorageType.S3, json.convertValue(data, StorageFactory.Settings.class)));
    }

    @Test
    void editsPublishOnlyAfterReferenceChecks(@TempDir Path root) throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:storageedit;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema.sql")).execute(source);
        var db = new JdbcTemplate(source);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setMapperLocations(new ClassPathResource("mapper/StorageInstanceMapper.xml"));
        var instances = new SqlSessionTemplate(factory.getObject()).getMapper(StorageInstanceMapper.class);
        var registry = new StorageRegistry(new StorageFactory(root.toString(), ""), instances,
                new TransactionTemplate(new DataSourceTransactionManager(source)), json, "A".repeat(43), "photos", "");
        registry.start();
        try {
            var draft = new StorageRegistry.Input(null, "家庭 NAS", StorageType.LOCAL, local(0, "media").config(), 0L);
            assertTrue(draft.storageId().matches("st_[A-Za-z0-9_-]{22}"));
            registry.save(draft);
            registry.save(new StorageRegistry.Input(draft.storageId(), "改名后的存储", draft.type(), draft.config(), 1L));
            assertEquals("改名后的存储", registry.list().stream().filter(row -> row.storageId().equals(draft.storageId()))
                    .findFirst().orElseThrow().name());
            registry.save(local(1, "videos", "photos"));
            assertEquals(List.of("videos", "photos"), registry.bucketMap().get("LOCAL"));
            db.update("INSERT INTO app_space (app_id,storage_id,bucket_name,space_code) VALUES ('app','LOCAL','photos','default')");
            assertThrows(ApiException.class, () -> registry.save(local(2, "videos")));
            var moved = json.convertValue(Map.of("buckets", List.of("photos"),
                    "folders", Map.of("photos", "新目录")), StorageFactory.Settings.class);
            assertThrows(ApiException.class, () -> registry.save(
                    new StorageRegistry.Input("LOCAL", "Local", StorageType.LOCAL, moved, 2L)));
            assertEquals(2L, registry.list().getFirst().version());
            assertEquals(List.of("videos", "photos"), registry.bucketMap().get("LOCAL"));
            registry.save(local(2, "photos"));
            assertEquals(List.of("photos"), registry.bucketMap().get("LOCAL"));
            registry.change("LOCAL", 3, "disable");
            assertNull(registry.defaultStorageId());
            assertThrows(ApiException.class, () -> registry.resolve(null));
            registry.start();
            assertNull(registry.defaultStorageId());
            registry.change("LOCAL", 4, "enable");
            assertNull(registry.defaultStorageId());
            registry.change("LOCAL", 5, "default");
            assertEquals("LOCAL", registry.defaultStorageId());
            registry.change("LOCAL", 5, "clear-default");
            assertNull(registry.defaultStorageId());
            assertEquals("LOCAL", registry.resolve("LOCAL"));
        } finally {
            registry.close();
        }
    }

    @Test
    void nodesRefreshChangedInstancesAndKeepWorkingSnapshotOnFailure(@TempDir Path root) throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:refresh;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/schema.sql")).execute(source);
        var db = new JdbcTemplate(source);
        var mapper = new MybatisSqlSessionFactoryBean();
        mapper.setDataSource(source);
        mapper.setMapperLocations(new ClassPathResource("mapper/StorageInstanceMapper.xml"));
        var instances = new SqlSessionTemplate(mapper.getObject()).getMapper(StorageInstanceMapper.class);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var a = new StorageRegistry(new StorageFactory(root.toString(), ""), instances, tx, json, "A".repeat(43), "photos", "");
        var b = new StorageRegistry(new StorageFactory(root.toString(), ""), instances, tx, json, "A".repeat(43), "photos", "");
        a.start();
        b.start();
        try {
            var local = b.require("LOCAL");
            var initial = b.bucketMap();
            b.refresh();
            assertSame(initial, b.bucketMap());
            assertNull(instances.versions().getFirst().getConfigCiphertext());

            var draft = new StorageRegistry.Input("nas", "NAS", StorageType.LOCAL, local(0, "media").config(), 0L);
            a.save(draft);
            a.change("nas", 1, "default");
            assertThrows(ApiException.class, () -> b.change("LOCAL", 1, "clear-default"));
            b.refresh();
            assertEquals("nas", b.defaultStorageId());
            var nas = b.require("nas");
            assertSame(local, b.require("LOCAL"));
            a.change("nas", 1, "clear-default");
            b.refresh();
            assertNull(b.defaultStorageId());
            assertSame(nas, b.require("nas"));

            a.save(new StorageRegistry.Input("nas", "Renamed", StorageType.LOCAL, draft.config(), 1L));
            b.refresh();
            assertSame(nas, b.require("nas"));
            assertEquals("Renamed", b.list().stream().filter(row -> row.storageId().equals("nas")).findFirst().orElseThrow().name());

            a.save(local(1, "photos", "videos"));
            a.change("nas", 2, "disable");
            String sql = "UPDATE storage_instance SET config_ciphertext=? WHERE storage_id='nas'";
            var saved = db.queryForObject("SELECT config_ciphertext FROM storage_instance WHERE storage_id='nas'", String.class);
            db.update(sql, "invalid");
            new StorageRefreshJob(b).refresh();
            assertSame(local, b.require("LOCAL"));
            assertSame(nas, b.require("nas"));
            db.update(sql, saved);
            b.refresh();
            assertThrows(ApiException.class, () -> b.require("nas"));
            assertNotSame(local, b.require("LOCAL"));
            assertEquals(List.of("photos", "videos"), b.bucketMap().get("LOCAL"));
            assertThrows(ApiException.class, () -> nas.browse("media", "", null));

            a.change("nas", 3, "enable");
            b.refresh();
            assertNotSame(nas, b.require("nas"));
            a.change("nas", 4, "disable");
            a.change("nas", 5, "delete");
            b.refresh();
            assertEquals(1, b.list().size());
            assertThrows(ApiException.class, () -> b.require("nas"));
        } finally {
            b.close();
            a.close();
        }
    }

    private StorageRegistry.Input local(long version, String... buckets) {
        var settings = json.convertValue(Map.of("buckets", buckets), StorageFactory.Settings.class);
        return new StorageRegistry.Input("LOCAL", "Local", StorageType.LOCAL, settings, version);
    }
}
