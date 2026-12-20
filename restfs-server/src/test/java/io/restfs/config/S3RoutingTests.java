package io.restfs.config;

import io.restfs.api.ErrorHandler;
import io.restfs.storage.StorageException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkClientException;

import java.net.SocketException;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class S3RoutingTests {
    @Test
    void directByDefaultOnlyForLocalAddresses() {
        assertTrue(S3Config.localEndpoint(URI.create("http://192.168.1.2:9000")));
        assertTrue(S3Config.localEndpoint(URI.create("http://localhost:9000")));
        assertTrue(S3Config.localEndpoint(URI.create("http://[::1]:9000")));
        assertFalse(S3Config.localEndpoint(URI.create("https://storage.example.org")));
        assertFalse(S3Config.localEndpoint(URI.create("https://8.8.8.8")));
        assertFalse(S3Config.localEndpoint(null));
    }

    @Test
    void transportFailureSignalsRetryWithoutExposingDetails() {
        var sdk = SdkClientException.create("S3 error", new SocketException("connection aborted"));
        var response = new ErrorHandler().unavailable(new StorageException(sdk));
        assertEquals(503, response.getStatusCode().value());
        assertEquals("1", response.getHeaders().getFirst("Retry-After"));
        assertEquals(new ErrorHandler.ErrorBody("BACKEND_UNAVAILABLE", "Backend unavailable"), response.getBody());
    }
}
