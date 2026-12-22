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
            registry.save(local(1, "videos", "photos"));
            assertEquals(List.of("videos", "photos"), registry.bucketMap().get("LOCAL"));
            db.update("INSERT INTO app_storage VALUES ('app','LOCAL','photos','Photos',0)");
            assertThrows(ApiException.class, () -> registry.save(local(2, "videos")));
            var moved = json.convertValue(Map.of("buckets", List.of("photos"),
                    "folders", Map.of("photos", "新目录")), StorageFactory.Settings.class);
            assertThrows(ApiException.class, () -> registry.save(
                    new StorageRegistry.Input("LOCAL", "Local", StorageType.LOCAL, moved, 2L)));
            assertEquals(2L, registry.list().getFirst().version());
            assertEquals(List.of("videos", "photos"), registry.bucketMap().get("LOCAL"));
            registry.save(local(2, "photos"));
            assertEquals(List.of("photos"), registry.bucketMap().get("LOCAL"));
        } finally {
            registry.close();
        }
    }

    private StorageRegistry.Input local(long version, String... buckets) {
        var settings = json.convertValue(Map.of("buckets", buckets), StorageFactory.Settings.class);
        return new StorageRegistry.Input("LOCAL", "Local", StorageType.LOCAL, settings, version);
    }
}
