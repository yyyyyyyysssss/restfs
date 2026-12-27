package io.restfs.storage;

import io.restfs.storage.StorageBrowser.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class DirectoryCacheTests {
    @TempDir Path root;

    @Test void concurrentReadsShareSortedSnapshotAcrossPageSizes() throws Exception {
        var scans = new AtomicInteger();
        var storage = new ManagedStorage(new LocalStorageProvider(root.toString()) {
            @Override public void scan(String bucket, String path, Consumer<Item> accept) {
                scans.incrementAndGet();
                for (String name : List.of("z", "d", "b", "a", "a", "hidden.tmp"))
                    accept.accept(new Item(name, false, 1));
            }
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var reads = new ArrayList<Future<Page>>();
            for (int i = 0; i < 10; i++)
                reads.add(pool.submit(() -> storage.browse("docs", "", null, 2, false)));
            for (var read : reads) assertEquals("b", read.get().next());
        }
        var page = storage.browse("docs", "", "b", 1, false);
        assertEquals("d", page.next());
        assertEquals("hidden.tmp", storage.browse("docs", "", "d", 1, false).next());
        assertNull(storage.browse("docs", "", "hidden.tmp", 1, false).next());
        assertEquals(1, scans.get());
        storage.browse("docs", "", null, 2, true);
        storage.browse("other", "", null);
        assertEquals(3, scans.get());
    }

    @Test void managedWritesAndPhysicalChangesShareDirectoryListings() {
        var storage = new ManagedStorage(new LocalStorageProvider(root.toString()));
        var key = new ObjectKey("docs", "a".repeat(32) + ".txt", null, "demo");
        assertTrue(storage.browse("docs", "", null).items().isEmpty());
        storage.upload(key, "text/plain", () -> new java.io.ByteArrayInputStream(new byte[]{1}), 1);
        assertFalse(Files.exists(root.resolve("docs/.restfs")));
        assertEquals("app-demo", storage.browse("docs", "", null).items().getFirst().name());
        String folder = "app-demo/aa";
        assertEquals(key.key(), storage.browse("docs", folder, null).items().getFirst().name());
        storage.change(new Change(Action.RENAME, "docs", folder, key.key(), false, "test.upload"));
        assertEquals("test.upload", storage.browse("docs", folder, null).items().getFirst().name());
        assertTrue(storage.createFile(new Destination("docs", folder, key.key() + ".thumb-128.jpg"),
                new java.io.ByteArrayInputStream(new byte[]{2}), 1, "image/jpeg"));
        assertEquals(2, storage.browse("docs", folder, null).items().size());
    }

    @Test void customLayoutIsUsedForWritesAndDirectoryInvalidation() throws java.io.IOException {
        var storage = new ManagedStorage(new LocalStorageProvider(root.toString()) {
            @Override public ManagedLayout managedLayout() { return new ManagedLayout(2); }
        });
        var key = new ObjectKey("docs", "ab12" + "0".repeat(28), null, "demo");
        String folder = "app-demo/ab/12";
        Files.createDirectories(root.resolve("docs").resolve(folder));
        assertTrue(storage.browse("docs", folder, null).items().isEmpty());
        storage.upload(key, "text/plain", () -> new java.io.ByteArrayInputStream(new byte[]{1}), 1);
        assertEquals(key.key(), storage.browse("docs", folder, null).items().getFirst().name());
        storage.delete(key);
        assertTrue(storage.browse("docs", folder, null).items().isEmpty());
    }

    @Test void overflowKeepsOnlyTheRequestedPageAndRescans() {
        var scans = new AtomicInteger();
        var storage = new ManagedStorage(new LocalStorageProvider(root.toString()) {
            @Override public void scan(String bucket, String path, Consumer<Item> accept) {
                scans.incrementAndGet();
                for (String name : List.of("z", "a", "g", "c", "b", "x", "d"))
                    accept.accept(new Item(name, false, 1));
            }
        }, new DirectoryCache(4096, 400));
        assertEquals("d", storage.browse("docs", "", "b", 2, false).next());
        var last = storage.browse("docs", "", "d", 3, false);
        assertEquals(List.of("g", "x", "z"), last.items().stream().map(Item::name).toList());
        assertNull(last.next());
        assertEquals(2, scans.get());
    }

    @Test void refreshAndMutationsInvalidateTheAffectedDirectories() throws Exception {
        var storage = new ManagedStorage(new LocalStorageProvider(root.toString()));
        assertTrue(storage.browse("docs", "", null).items().isEmpty());
        Files.createDirectories(root.resolve("docs/remote"));
        assertTrue(storage.browse("docs", "", null).items().isEmpty());
        assertEquals(1, storage.browse("docs", "", null, 100, true).items().size());
        storage.change(new Change(Action.MKDIR, "docs", "", "folder", true, null));
        assertEquals(2, storage.browse("docs", "", null).items().size());
        assertTrue(storage.browse("docs", "folder", null).items().isEmpty());
        storage.createFile(new Destination("docs", "folder", "test"), new ByteArrayInputStream(new byte[1]), 1, "text/plain");
        assertEquals("test", storage.browse("docs", "folder", null).items().getFirst().name());
        storage.change(new Change(Action.RENAME, "docs", "", "folder", true, "new"));
        assertTrue(storage.browse("docs", "folder", null).items().isEmpty());
        assertEquals(1, storage.browse("docs", "new", null).items().size());
        storage.delete(new ObjectKey("docs", "test", "new/test"));
        assertTrue(storage.browse("docs", "new", null).items().isEmpty());
    }

    @Test void webDavStreamsDirectChildrenAndRejectsDoctypes() throws Exception {
        var base = java.net.URI.create("https://example.org/dav/");
        var xml = """
                <d:multistatus xmlns:d="DAV:">
                  <d:response><d:href>/dav/</d:href></d:response>
                  <d:response><d:href>/dav/my%20file.txt</d:href><d:propstat><d:prop>
                    <d:getcontentlength>6</d:getcontentlength>
                  </d:prop></d:propstat></d:response>
                  <d:response><d:href>/dav/images</d:href><d:resourcetype><d:collection/></d:resourcetype></d:response>
                  <d:response><d:href>/dav/images/nested</d:href></d:response>
                </d:multistatus>
                """;
        var entries = new ArrayList<Item>();
        WebDavStorageProvider.readDirectory(new ByteArrayInputStream(xml.getBytes()), base, entries::add);
        assertEquals(List.of(new Item("my file.txt", false, 6), new Item("images", true, 0)), entries);
        var unsafe = new ByteArrayInputStream(("<!DOCTYPE multistatus>" + xml).getBytes());
        assertThrows(javax.xml.stream.XMLStreamException.class,
                () -> WebDavStorageProvider.readDirectory(unsafe, base, entries::add));
    }

    @Test void nativeCursorIsForwardedUnchanged() {
        var calls = new AtomicInteger();
        var storage = new ManagedStorage(new LocalStorageProvider(root.toString()) {
            @Override public PaginationStrategy paginationStrategy() { return PaginationStrategy.NATIVE; }
            @Override public Page browse(String bucket, String path, String cursor, int limit, boolean refresh) {
                assertEquals("opaque+token=", cursor);
                assertEquals(12, limit);
                calls.incrementAndGet();
                return new Page(List.of(), "next");
            }
        });
        for (int i = 0; i < 2; i++)
            assertEquals("next", storage.browse("docs", "", "opaque+token=", 12, false).next());
        assertEquals(2, calls.get());
    }
}
