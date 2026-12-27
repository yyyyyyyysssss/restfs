package io.restfs.storage;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.restfs.access.FileAccessHandler;
import io.restfs.api.ApiException;
import io.restfs.file.FileObject;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class S3RedirectTests {
    private final StorageFactory factory = new StorageFactory(".", "127.0.0.1,127.0.0.2");

    private StorageProvider storage(Map<String, Object> options) {
        var config = new HashMap<String, Object>(Map.of("buckets", List.of("photos"),
                "endpoint", "http://127.0.0.1:9000", "publicEndpoint", "https://127.0.0.2",
                "pathStyle", true, "accessKey", "test", "secretKey", "secret", "sessionToken", "temporary"));
        config.putAll(options);
        return new ManagedStorage(factory.create("cloud", StorageType.S3,
                new ObjectMapper().convertValue(config, StorageFactory.Settings.class)));
    }

    @Test void failedProbeCleanupCanBeRetriedAndIsIdempotent() {
        var registry = mock(StorageRegistry.class);
        var input = mock(StorageRegistry.Input.class, RETURNS_DEEP_STUBS);
        when(input.config().buckets()).thenReturn(List.of("photos"));
        var storage = mock(S3StorageProvider.class);
        when(registry.directTestClient(input)).thenReturn(storage);
        var object = new S3StorageProvider.ProbeObject("photos", "probe", "version1", "random");
        when(storage.createProbe("photos")).thenReturn(object);
        when(storage.redirect(any())).thenReturn(Optional.of(java.net.URI.create("https://store.example/probe")));
        doThrow(new StorageException("temporary")).doNothing().when(storage).deleteProbe(object);
        var probes = new DirectDownloadProbes(registry);
        var ticket = probes.start(input);
        assertThrows(StorageException.class, () -> probes.finish(ticket.id()));
        verify(storage, never()).close();
        probes.finish(ticket.id());
        probes.finish(ticket.id());
        probes.close();
        verify(storage, times(2)).deleteProbe(object);
        verify(storage).close();
    }

    @Test void signingFailureAlsoDeletesProbeAndReleasesCapacity() {
        var registry = mock(StorageRegistry.class);
        var input = mock(StorageRegistry.Input.class, RETURNS_DEEP_STUBS);
        when(input.config().buckets()).thenReturn(List.of("photos"));
        var storage = mock(S3StorageProvider.class);
        when(registry.directTestClient(input)).thenReturn(storage);
        var object = new S3StorageProvider.ProbeObject("photos", "probe", null, "random");
        when(storage.createProbe("photos")).thenReturn(object);
        when(storage.redirect(any())).thenThrow(new StorageException("signing"));
        var probes = new DirectDownloadProbes(registry);
        for (int i = 0; i < 17; i++) assertThrows(StorageException.class, () -> probes.start(input));
        verify(storage, times(17)).deleteProbe(object);
        verify(storage, times(17)).close();
    }

    @Test void proxyByDefaultAndBoundedPresign() {
        var key = new ObjectKey("photos", "managed", "folder/a b.jpg");
        var request = new StorageProvider.Download(key, "image/jpeg", null, Instant.now().plusSeconds(60));
        try (var proxy = storage(Map.of()); var direct = storage(Map.of("downloadMode", "REDIRECT"))) {
            assertTrue(proxy.redirect(request).isEmpty());
            var uri = direct.redirect(request).orElseThrow();
            assertEquals("127.0.0.2", uri.getHost());
            assertEquals("/photos/folder/a b.jpg", uri.getPath());
            assertTrue(uri.getQuery().contains("X-Amz-Security-Token=temporary"));
            assertTrue(uri.getQuery().contains("X-Amz-Signature="));
            long ttl = Long.parseLong(uri.getQuery().split("X-Amz-Expires=")[1].split("&")[0]);
            assertTrue(ttl > 0 && ttl < 60);
            assertTrue(direct.redirect(new StorageProvider.Download(key, "image/jpeg", null, Instant.EPOCH)).isEmpty());
        }
        assertThrows(ApiException.class, () -> storage(Map.of("downloadMode", "REDIRECT", "presignExpireSeconds", 0)));
        assertThrows(ApiException.class, () -> storage(Map.of("downloadMode", "REDIRECT",
                "publicEndpoint", "https://unexpected.example")));
    }

    @Test void signingErrorsUseTheStorageErrorContract() {
        var failure = SdkClientException.create("signing failed");
        var signer = mock(S3Presigner.class, invocation -> {
            if (invocation.getMethod().getName().equals("presignGetObject")) throw failure;
            return null;
        });
        try (var direct = new S3StorageProvider(mock(S3Client.class), signer, 60, 0)) {
            var preview = new StorageProvider.Download(new ObjectKey("photos", "video"), "video/mp4", null, null);
            var error = assertThrows(StorageException.class, () -> direct.redirect(preview));
            assertSame(failure, error.getCause());
        }
    }

    @Test void previewUsesAbsoluteExpiryAndAttachmentsStayUncached() {
        var key = new ObjectKey("photos", "video");
        var expiry = Instant.now().plusSeconds(90);
        var preview = new StorageProvider.Download(key, "video/mp4", null, expiry);
        var attachment = new StorageProvider.Download(key, "video/mp4", "attachment", expiry);
        try (var direct = storage(Map.of("downloadMode", "REDIRECT", "previewCacheSeconds", 300))) {
            var query = direct.redirect(preview).orElseThrow().getQuery();
            assertTrue(query.contains("response-cache-control=private, must-revalidate"));
            var until = java.time.ZonedDateTime.parse(query.split("response-expires=")[1].split("&")[0],
                    java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            assertFalse(until.isAfter(expiry));
            assertTrue(until.isAfter(Instant.now()));
            var download = direct.redirect(attachment).orElseThrow().getQuery();
            assertTrue(download.contains("response-cache-control=no-store"));
            assertFalse(download.contains("response-expires="));
        }
    }

    @Test void mutableReferencesUseCurrentSizeAndOnlyReliableRangeValidators() {
        var registry = mock(StorageRegistry.class);
        var storage = mock(StorageProvider.class);
        when(registry.require("nas")).thenReturn(storage);
        when(storage.type()).thenReturn(StorageType.SMB);
        var file = new FileObject();
        file.setStorageId("nas");
        file.setBucketName("photos");
        file.setObjectKey("original");
        file.setExternalPath("movie.mp4");
        file.setContentType("video/mp4");
        file.setEtag("old");
        file.setFileSize(10L);
        var handler = new FileAccessHandler(registry, ObservationRegistry.NOOP, new SimpleMeterRegistry());
        when(storage.stat(any())).thenReturn(Optional.of(new StorageProvider.Metadata("new", 100)));
        var request = new MockHttpServletRequest("GET", "/");
        request.addHeader("Range", "bytes=40-45");
        request.addHeader("If-Range", "\"old\"");
        var response = handler.read(request, file, false, false);
        assertEquals(200, response.getStatusCode().value());
        assertEquals(100, response.getHeaders().getContentLength());
        assertEquals("\"new\"", response.getHeaders().getETag());
        assertEquals(-1, response.getHeaders().getLastModified());
        request.removeHeader("If-Range");
        request.addHeader("If-Range", "\"new\"");
        assertEquals(206, handler.read(request, file, false, false).getStatusCode().value());
        when(storage.stat(any())).thenReturn(Optional.of(new StorageProvider.Metadata("new", 100, null, false)));
        var uncertain = handler.read(request, file, false, false);
        assertEquals(200, uncertain.getStatusCode().value());
        assertNull(uncertain.getHeaders().getETag());
        assertEquals("no-store", uncertain.getHeaders().getCacheControl());
    }

    @Test void redirectsOnlyOriginalGetsAfterRangeValidation() {
        var registry = mock(StorageRegistry.class);
        var handler = new FileAccessHandler(registry, ObservationRegistry.NOOP, new SimpleMeterRegistry());
        var file = new FileObject();
        file.setStorageId("cloud");
        file.setBucketName("photos");
        file.setObjectKey("original");
        file.setOriginalName("my video.mp4");
        file.setContentType("video/mp4");
        file.setFileSize(100L);
        file.setCreatedAt(LocalDateTime.now());
        file.setEtag("test");
        try (var direct = storage(Map.of("downloadMode", "REDIRECT", "presignExpireSeconds", 300))) {
            when(registry.require("cloud")).thenReturn(direct);
            var request = new MockHttpServletRequest("GET", "/");
            var result = handler.read(request, file, true, false);
            assertEquals(302, result.getStatusCode().value());
            assertEquals("no-store", result.getHeaders().getCacheControl());
            var query = URLDecoder.decode(result.getHeaders().getLocation().getRawQuery(), StandardCharsets.UTF_8);
            assertTrue(query.contains("response-content-disposition=attachment"));
            assertTrue(query.contains("X-Amz-Expires=300"));
            assertEquals(200, handler.read(request, file, false, false, null).getStatusCode().value());
            for (String active : List.of("text/html", "application/javascript", "image/svg+xml", "application/xml")) {
                file.setContentType(active);
                var inline = handler.read(request, file, false, false);
                assertEquals(200, inline.getStatusCode().value());
                assertTrue(inline.getHeaders().getFirst("Content-Security-Policy").contains("sandbox"));
            }
            file.setContentType("video/mp4");
            request.setParameter("redirect", "manual");
            var manual = handler.read(request, file, false, false);
            assertEquals(204, manual.getStatusCode().value());
            assertNotNull(manual.getHeaders().getLocation());
            assertEquals("no-store", manual.getHeaders().getCacheControl());
            request.removeParameter("redirect");
            request.addHeader("Range", "bytes=4-8");
            assertEquals(302, handler.read(request, file, false, false).getStatusCode().value());
            request.removeHeader("Range");
            request.addHeader("Range", "bytes=4-8,12-15");
            assertEquals(206, handler.read(request, file, false, false).getStatusCode().value());
            request.removeHeader("Range");
            request.addHeader("Range", "bytes=100-");
            assertEquals(416, handler.read(request, file, false, false).getStatusCode().value());
            request.setMethod("HEAD");
            assertEquals(200, handler.read(request, file, false, false).getStatusCode().value());
        }
    }
}
