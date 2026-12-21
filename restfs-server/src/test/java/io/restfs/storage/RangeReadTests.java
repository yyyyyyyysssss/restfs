package io.restfs.storage;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.restfs.access.FileAccessHandler;
import io.restfs.file.FileObject;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.impl.AbstractSftpClient;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RangeReadTests {
    @Test
    void adjacentPartsShareOneReadAndKeepTheirFraming() throws Exception {
        var registry = mock(StorageRegistry.class);
        var provider = mock(StorageProvider.class);
        when(registry.require("store")).thenReturn(provider);
        var file = new FileObject();
        file.setStorageId("store");
        file.setBucketName("docs");
        file.setObjectKey("abc");
        file.setFileSize(10L);
        file.setContentType("video/mp4");
        file.setCreatedAt(LocalDateTime.now());
        file.setEtag("etag");
        when(provider.open(file.location(), 2, 4)).thenReturn(new ByteArrayInputStream("cdef".getBytes()));
        var request = new MockHttpServletRequest("GET", "/content");
        request.addHeader("Range", "bytes=2-3,4-5");
        var handler = new FileAccessHandler(registry, ObservationRegistry.NOOP, new SimpleMeterRegistry());
        var response = handler.read(request, file, false, false);
        var output = new ByteArrayOutputStream();
        response.getBody().writeTo(output);
        assertEquals(206, response.getStatusCode().value());
        assertEquals(output.size(), response.getHeaders().getContentLength());
        assertTrue(output.toString().contains("bytes 2-3/10\r\n\r\ncd\r\n"));
        assertTrue(output.toString().contains("bytes 4-5/10\r\n\r\nef\r\n"));
        verify(provider).open(file.location(), 2, 4);
        verifyNoMoreInteractions(provider);
    }

    @Test
    void davCancelsUnreadTailsAndRejectsWrongOffsets() throws Exception {
        var get = new HttpGet("https://example.invalid/movie");
        var full = new BasicClassicHttpResponse(200);
        full.setEntity(new ByteArrayEntity("abcdef".getBytes(), null));
        try (var in = WebDavStorageProvider.rangeBody(get, full, 2, 2)) {
            assertArrayEquals("cd".getBytes(), in.readAllBytes());
        }
        assertTrue(get.isCancelled());
        var partial = new BasicClassicHttpResponse(206);
        partial.setEntity(new ByteArrayEntity("cd".getBytes(), null));
        partial.setHeader("Content-Range", "bytes 2-3/6");
        var correct = new HttpGet("https://example.invalid/movie");
        try (var in = WebDavStorageProvider.rangeBody(correct, partial, 2, 2)) {
            assertArrayEquals("cd".getBytes(), in.readAllBytes());
        }
        assertFalse(correct.isCancelled());
        var wrong = new HttpGet("https://example.invalid/movie");
        assertThrows(IOException.class, () -> WebDavStorageProvider.rangeBody(wrong, partial, 3, 2));
        assertTrue(wrong.isCancelled());
    }

    @Test
    void sftpPipelinesFromTheSeekOffsetWithoutStat() throws Exception {
        var client = mock(AbstractSftpClient.class, RETURNS_DEEP_STUBS);
        var handle = mock(SftpClient.CloseableHandle.class);
        when(handle.isOpen()).thenReturn(true);
        when(handle.getIdentifier()).thenReturn(new byte[]{1});
        when(client.open("movie", SftpClient.OpenMode.Read)).thenReturn(handle);
        when(client.getChannel().getLocalWindow().getMaxSize()).thenReturn(1024L * 1024);
        when(client.getSession().createBuffer(anyByte(), anyInt())).thenReturn(new ByteArrayBuffer(100));
        long offset = 5L << 30;
        when(client.send(eq(5), any())).thenAnswer(call -> {
            var packet = call.getArgument(1, org.apache.sshd.common.util.buffer.Buffer.class);
            packet.getBytes();
            assertEquals(offset, packet.getLong());
            throw new IOException("stop after first READ");
        });
        try (var input = SftpStorageProvider.readRange(client, "movie", offset, offset + 65536)) {
            assertThrows(IOException.class, input::read);
        }
        verify(client).send(eq(5), any());
        verify(client, never()).stat("movie");
        verify(handle).close();
    }
}
