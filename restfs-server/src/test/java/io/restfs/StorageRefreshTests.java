package io.restfs;

import io.restfs.storage.StorageRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("test")
@DirtiesContext
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:refreshjob;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "restfs.db.type=mysql", "restfs.auth.master-key=" + TestApps.MASTER,
        "restfs.storage.refresh-interval=100ms", "file.root=target/refresh-objects"
})
class StorageRefreshTests {
    @Test
    void mysqlProfilePollsWithoutAnExplicitRefresh(@Autowired StorageRegistry registry,
                                                   @Autowired JdbcTemplate db) throws Exception {
        var client = registry.require("LOCAL");
        assertEquals("LOCAL", registry.defaultStorageId());
        assertEquals(1, db.update("UPDATE storage_instance SET is_default=false WHERE storage_id='LOCAL'"));
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (registry.defaultStorageId() != null && System.nanoTime() < deadline) Thread.sleep(25);
        assertNull(registry.defaultStorageId());
        assertSame(client, registry.require("LOCAL"));
    }
}
