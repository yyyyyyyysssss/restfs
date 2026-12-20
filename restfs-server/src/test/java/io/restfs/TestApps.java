package io.restfs;

import io.restfs.auth.AppSecrets;
import io.restfs.auth.AppTokens;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

final class TestApps {
    static final String MASTER = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    static final String SECRET = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE";

    static void seed(JdbcTemplate db, String id) throws Exception {
        seed(db, id, false);
    }

    static void seed(JdbcTemplate db, String id, boolean s3) throws Exception {
        db.update("""
                MERGE INTO app (app_id, app_name, secret_ciphertext, permissions, max_size) KEY(app_id)
                VALUES (?, ?, ?, 'UPLOAD,GRANT,READ,CHECK,SIGN,DELETE,PUBLIC,MONITOR',10737418240)
                """, id, id, AppSecrets.encrypt(MASTER, id, SECRET));
        db.update("DELETE FROM app_storage WHERE app_id=?", id);
        int index = 0;
        var buckets = s3 ? "test-bucket,other-bucket,restfs,atlas,imtp" : "restfs,atlas,imtp,test-bucket,other-bucket";
        for (String storage : new String[]{"LOCAL","SFTP","S3"})
            for (String bucket : buckets.split(","))
                db.update("INSERT INTO app_storage VALUES (?,?,?,?,?)",id,storage,bucket,bucket,index++);
    }

    static String bearer(String id) {
        return "Bearer " + AppTokens.sign(id, SECRET, AppTokens.Type.APP, 600, Map.of());
    }
}
