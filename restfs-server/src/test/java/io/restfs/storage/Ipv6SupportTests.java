package io.restfs.storage;

import io.restfs.api.ApiException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class Ipv6SupportTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test void acceptsBracketedIpv6EndpointsAndAllowlistNormalization() throws Exception {
        var open = new StorageFactory(".", "");
        try (var s3 = open.create("v6s3", StorageType.S3, json.convertValue(Map.of(
                "buckets", List.of("photos"),
                "endpoint", "http://[2001:db8::1]:9000",
                "accessKey", "ak",
                "secretKey", "sk"), StorageFactory.Settings.class))) {
            assertEquals(StorageType.S3, s3.type());
        }
        try (var dav = open.create("v6dav", StorageType.WEBDAV, json.convertValue(Map.of(
                "buckets", List.of("photos"),
                "endpoint", "https://[2001:db8::2]/dav",
                "username", "alice",
                "password", "secret"), StorageFactory.Settings.class))) {
            assertEquals(StorageType.WEBDAV, dav.type());
        }

        var allowlisted = new StorageFactory(".", "[::1]");
        try (var localV6 = allowlisted.create("v6loop", StorageType.WEBDAV, json.convertValue(Map.of(
                "buckets", List.of("photos"),
                "endpoint", "http://[::1]:8080/dav",
                "username", "alice",
                "password", "secret"), StorageFactory.Settings.class))) {
            assertEquals(StorageType.WEBDAV, localV6.type());
        }
    }

    @Test void blocksRestrictedIpv6AndIpv4ZeroNetworkAddresses() {
        var factory = new StorageFactory(".", "");
        for (String endpoint : List.of(
                "http://[::1]:9000",
                "http://[::]:9000",
                "http://[fe80::1]:9000",
                "http://[fd00:ec2::254]/latest/meta-data",
                "http://0.0.0.1:9000")) {
            var settings = json.convertValue(Map.of(
                    "buckets", List.of("photos"),
                    "endpoint", endpoint,
                    "accessKey", "ak",
                    "secretKey", "sk"), StorageFactory.Settings.class);
            assertThrows(ApiException.class, () -> factory.create("blocked", StorageType.S3, settings),
                    "Expected restricted host rejection for " + endpoint);
        }
    }

    @Test void normalizesBracketedIpv6HostForSameLocation() {
        var bare = json.convertValue(Map.of("host", "2001:db8::1", "username", "u", "root", "/data"),
                StorageFactory.Settings.class);
        var bracketed = json.convertValue(Map.of("host", "[2001:db8::1]", "username", "u", "root", "/data"),
                StorageFactory.Settings.class);
        assertTrue(bare.sameLocation(StorageType.SFTP, bracketed));
        assertEquals("2001:db8::1", StorageFactory.normalizeHost("[2001:db8::1]"));
    }
}
