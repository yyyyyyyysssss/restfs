package io.restfs.storage;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.ByteArrayInputStream;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class S3ReadTests {
    @Test
    void longSeekUsesLargerContinuationAndAbortsOnClose() throws Exception {
        var client = mock(S3Client.class);
        var requests = new ArrayList<GetObjectRequest>();
        var aborted = new AtomicBoolean();
        int mib = 1024 * 1024;
        when(client.getObject(org.mockito.ArgumentMatchers.<Consumer<GetObjectRequest.Builder>>any()))
                .thenAnswer(invocation -> {
                    Consumer<GetObjectRequest.Builder> configure = invocation.getArgument(0);
                    var builder = GetObjectRequest.builder();
                    configure.accept(builder);
                    var request = builder.build();
                    requests.add(request);
                    String range = request.range().replace("bytes=", "bytes ");
                    byte[] bytes = requests.size() == 1 ? new byte[4 * mib] : new byte[]{42};
                    return new ResponseInputStream<>(GetObjectResponse.builder().eTag("\"v1\"")
                            .contentRange(range + "/" + (64 * mib)).build(),
                            AbortableInputStream.create(new ByteArrayInputStream(bytes), () -> aborted.set(true)));
                });
        try (var provider = new S3StorageProvider(client);
             var in = provider.open(new ObjectKey("restfs", "movie"), 1, 48L * mib)) {
            in.skipNBytes(4L * mib);
            assertEquals(1, requests.size());
            assertEquals(42, in.read());
        }
        assertEquals(2, requests.size());
        assertEquals("bytes=1-4194304", requests.getFirst().range());
        assertEquals("bytes=4194305-37748736", requests.getLast().range());
        assertEquals("\"v1\"", requests.getLast().ifMatch());
        assertTrue(aborted.get());
    }

    @Test
    void resetOnPrefixCanUsePlainGetWithoutServingOrDrainingTheTail() throws Exception {
        var client = mock(S3Client.class);
        var ranges = new ArrayList<String>();
        var aborted = new AtomicBoolean();
        var key = new ObjectKey("restfs", "digest", "folder/movie");
        when(client.getObject(org.mockito.ArgumentMatchers.<Consumer<GetObjectRequest.Builder>>any()))
                .thenAnswer(invocation -> {
                    Consumer<GetObjectRequest.Builder> configure = invocation.getArgument(0);
                    var builder = GetObjectRequest.builder();
                    configure.accept(builder);
                    var request = builder.build();
                    assertEquals(key.externalPath(), request.key());
                    ranges.add(request.range());
                    if (request.range() != null)
                        throw SdkClientException.create("GET failed", new SocketException("Connection reset"));
                    return new ResponseInputStream<>(GetObjectResponse.builder().contentLength(3L).build(),
                            AbortableInputStream.create(new ByteArrayInputStream(new byte[]{1, 2, 3}), () -> aborted.set(true)));
                });
        try (var storage = new S3StorageProvider(client)) {
            try (var input = storage.open(key, 0, 1)) {
                assertArrayEquals(new byte[]{1}, input.readAllBytes());
            }
            assertTrue(aborted.get());
            assertThrows(StorageException.class, () -> storage.open(key, 2, 1));
            assertEquals(Arrays.asList("bytes=0-0", null, "bytes=2-2"), ranges);
        }
    }
}
