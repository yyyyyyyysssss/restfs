package io.restfs.storage;

import tools.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;

public final class TestStorage {
    public static void install(StorageRegistry registry, ObjectMapper mapper, Environment env) {
        var s3 = mapper.readValue("""
                {"storageId":"S3","name":"S3","type":"S3","config":{"buckets":["test-bucket","other-bucket"],
                "endpoint":"%s","accessKey":"test-access","secretKey":"test-secret","pathStyle":true}}
                """.formatted(env.getProperty("s3.endpoint")), StorageRegistry.Input.class);
        registry.save(s3);
        var saved = registry.list().stream().filter(i -> i.storageId().equals("S3")).findFirst().orElseThrow();
        org.junit.jupiter.api.Assertions.assertNull(saved.config().secretKey());
        org.junit.jupiter.api.Assertions.assertNull(saved.config().accessKey());
        registry.save(new StorageRegistry.Input("S3","Updated S3",saved.type(),saved.config(),saved.version()));
        registry.change("S3", 2, "default");
        registry.save(mapper.readValue("""
                {"storageId":"SFTP","name":"SFTP","type":"SFTP","config":{"buckets":["test-bucket","other-bucket"],
                "host":"127.0.0.1","port":%s,"username":"test","password":"mock","root":"/","fingerprint":"%s"}}
                """.formatted(env.getProperty("sftp.port"),env.getProperty("sftp.fingerprint")), StorageRegistry.Input.class));
    }
}
