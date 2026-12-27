package io.restfs.auth;

import io.restfs.access.FileAccessHandler;
import io.restfs.file.FileObject;
import io.restfs.storage.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class StorageExplorerTests {
    @Test
    void resolvesUnknownS3ObjectsAndReusesPreviewMetadata() {
        var registry = mock(StorageRegistry.class);
        var storage = mock(StorageProvider.class);
        var access = mock(FileAccessHandler.class);
        var explorer = new StorageExplorer(registry, null, access, new PhysicalFiles());
        when(registry.require("s3")).thenReturn(storage);
        when(storage.type()).thenReturn(StorageType.S3);
        when(storage.browse("media", "folder", null, 100, false)).thenReturn(new StorageBrowser.Page(List.of(
                new StorageBrowser.Item("hidden", false, 100),
                new StorageBrowser.Item("clip", false, 100),
                new StorageBrowser.Item("photo", false, 100),
                new StorageBrowser.Item("known.png", false, 100)), null));
        when(storage.stat(any())).thenAnswer(call -> {
            ObjectKey key = call.getArgument(0);
            return switch (key.externalPath()) {
                case "folder/hidden" -> throw new StorageException("denied");
                case "folder/clip" -> Optional.of(new StorageProvider.Metadata("a", 100, "video/mp4"));
                case "folder/photo" -> Optional.of(new StorageProvider.Metadata("b", 100, "application/octet-stream"));
                default -> throw new AssertionError(key);
            };
        });
        when(storage.open(new ObjectKey("media", "photo", "folder/photo"), 0, 32))
                .thenReturn(new ByteArrayInputStream(new byte[]{-1, -40, -1}));

        var page = explorer.list("s3", "media", "folder", null, 100, false);
        assertEquals(List.of("application/octet-stream", "video/mp4", "image/jpeg", "image/png"),
                page.items().stream().map(StorageExplorer.Entry::contentType).toList());
        verify(storage, times(3)).stat(any());

        explorer.read(null, "s3", "media", "folder/clip", false);
        verify(storage, times(4)).stat(any());
        var file = ArgumentCaptor.forClass(FileObject.class);
        verify(access).read(isNull(), file.capture(), eq(false), eq(true));
        assertEquals("video/mp4", file.getValue().getContentType());
    }
}
