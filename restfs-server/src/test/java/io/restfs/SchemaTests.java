package io.restfs;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.DriverManager;

import static org.junit.jupiter.api.Assertions.*;

class SchemaTests {
    @Test
    void repeatedInitializationKeepsDataAndRestoresMissingTables() throws Exception {
        var schema = new ResourceDatabasePopulator(new ClassPathResource("sql/schema.sql"));
        try (var db = DriverManager.getConnection("jdbc:h2:mem:schema;MODE=MySQL", "sa", "");
             var sql = db.createStatement()) {
            schema.populate(db);
            sql.execute("INSERT INTO upload_grant VALUES ('preserved', CURRENT_TIMESTAMP)");
            sql.execute("DROP TABLE file_object");
            sql.execute("DROP TABLE upload_session");
            schema.populate(db);
            try (var rows = sql.executeQuery("SELECT COUNT(*) FROM upload_grant")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
            sql.executeQuery("SELECT id FROM file_object WHERE 1=0").close();
            sql.executeQuery("SELECT id FROM upload_session WHERE 1=0").close();
        }
    }
}
