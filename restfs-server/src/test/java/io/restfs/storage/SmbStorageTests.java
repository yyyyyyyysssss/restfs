package io.restfs.storage;

import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.Directory;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import io.restfs.api.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import org.mockito.MockedConstruction;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SmbStorageTests {
    private static final ObjectKey KEY = new ObjectKey("photos", "ab12" + "0".repeat(28));

    private SmbStorageProvider provider(String root) {
        return new SmbStorageProvider("nas", 445, "media", "", "user", "password", root, Map.of("photos", ""), false);
    }

    @Test void signingIsNegotiatedByDefaultAndCanBeRequired() {
        assertFalse(SmbStorageProvider.config(false).isSigningRequired());
        assertTrue(SmbStorageProvider.config(false).isSigningEnabled());
        assertTrue(SmbStorageProvider.config(true).isSigningRequired());
    }

    @Test void rejectsUnsafeRootsButAllowsPhysicalFileNames() {
        assertThrows(ApiException.class, () -> provider("../folder"));
        assertThrows(ApiException.class, () -> provider("dir\\folder"));
        assertThrows(ApiException.class, () -> provider("folder:stream"));
        try (var storage = provider("active.UPLOAD")) {
            assertTrue(StorageBrowser.valid(".restfs"));
        }
    }

    @Test void reconnectsAfterAnIdleConnectionCloses() throws Exception {
        var first = mock(Connection.class);
        var second = mock(Connection.class);
        var session = mock(Session.class);
        when(first.authenticate(any())).thenReturn(session);
        when(second.authenticate(any())).thenReturn(session);
        var share = mock(DiskShare.class);
        when(share.isConnected()).thenReturn(true);
        when(first.isConnected()).thenReturn(true);
        when(second.isConnected()).thenReturn(true);
        when(session.connectShare("media")).thenReturn(share);
        try (var clients = mockConstruction(SMBClient.class,
                (client, ctx) -> when(client.connect("nas", 445)).thenReturn(ctx.getCount() == 1 ? first : second));
             var smb = provider("/")) {
            smb.probe(List.of("photos"));
            when(first.isConnected()).thenReturn(false);
            smb.probe(List.of("photos"));
            verify(first, timeout(2000)).close();
            assertEquals(2, clients.constructed().size());
        }
    }

    private static SMBApiException expired() {
        return new SMBApiException(NtStatus.STATUS_NETWORK_SESSION_EXPIRED.getValue(), null, "expired", null);
    }

    private final class Fixture implements AutoCloseable {
        final DiskShare first = mock(DiskShare.class), next = mock(DiskShare.class);
        final Connection connection = mock(Connection.class), replacement = mock(Connection.class);
        final Session session = mock(Session.class), fresh = mock(Session.class);
        final File before = mock(File.class, RETURNS_DEEP_STUBS), after = mock(File.class, RETURNS_DEEP_STUBS);
        final MockedConstruction<SMBClient> clients;
        final SmbStorageProvider smb;

        Fixture() {
            when(connection.isConnected()).thenReturn(true);
            when(replacement.isConnected()).thenReturn(true);
            when(connection.authenticate(any())).thenReturn(session);
            when(replacement.authenticate(any())).thenReturn(fresh);
            when(session.connectShare("media")).thenReturn(first, next);
            when(fresh.connectShare("media")).thenReturn(next);
            for (var disk : List.of(first, next)) {
                var dir = mock(Directory.class, RETURNS_DEEP_STUBS);
                when(disk.isConnected()).thenReturn(true);
                when(disk.openDirectory(anyString(), any(), any(), any(), any(), any())).thenReturn(dir);
                var handle = disk == first ? before : after;
                when(disk.openFile(anyString(), any(), any(), any(), any(), any())).thenReturn(handle);
                when(handle.getFileInformation().getInternalInformation().getIndexNumber()).thenReturn(42L);
                when(handle.getFileInformation().getStandardInformation().getEndOfFile()).thenReturn(5L);
            }
            clients = mockConstruction(SMBClient.class,
                    (client, ctx) -> when(client.connect("nas", 445)).thenReturn(ctx.getCount() == 1 ? connection : replacement));
            smb = provider("/");
        }

        @Override public void close() {
            try { smb.close(); } finally { clients.close(); }
        }
    }

    @Test void expiredStatDoesNotCloseAnotherReadersSession() throws Exception {
        try (var f = new Fixture()) {
            when(f.before.read(any(), eq(0L), anyInt(), anyInt())).thenReturn(1);
            try (var in = f.smb.open(KEY, 0, 1)) {
                doThrow(expired()).when(f.first).openFile(anyString(), any(), any(), any(), any(), any());
                assertEquals(5, f.smb.stat(KEY).orElseThrow().size());
                verify(f.connection, never()).close();
                verify(f.session, never()).close();
                assertEquals(0, in.read());
            }
            verify(f.connection).close();
            verify(f.connection, never()).close(true);
        }
    }

    @Test void staleTreeReusesSessionAndRestartsPartialScan() throws Exception {
        try (var f = new Fixture()) {
            var partial = mock(Directory.class);
            var healthy = mock(Directory.class);
            var entry = mock(FileIdBothDirectoryInformation.class, RETURNS_DEEP_STUBS);
            when(entry.getFileName()).thenReturn("stale");
            @SuppressWarnings("unchecked")
            Iterator<FileIdBothDirectoryInformation> iterator = mock(Iterator.class);
            when(iterator.hasNext()).thenReturn(true).thenThrow(new SMBApiException(
                    NtStatus.STATUS_NETWORK_NAME_DELETED.getValue(), null, "tree", null));
            when(iterator.next()).thenReturn(entry);
            when(partial.iterator()).thenReturn(iterator);
            when(healthy.iterator()).thenReturn(Collections.emptyIterator());
            when(f.first.openDirectory(eq(""), any(), any(), any(), any(), any())).thenReturn(partial);
            when(f.next.openDirectory(eq(""), any(), any(), any(), any(), any())).thenReturn(healthy);
            assertTrue(f.smb.browse("photos", "", null).items().isEmpty());
            verify(f.first).close();
            verify(f.session, times(2)).connectShare("media");
            verify(f.connection, never()).close();
        }
    }

    @Test void failedReadsRetryOnceButWritesNeverReplay() {
        try (var f = new Fixture()) {
            doThrow(expired()).when(f.first).openFile(anyString(), any(), any(), any(), any(), any());
            doThrow(expired()).when(f.next).openFile(anyString(), any(), any(), any(), any(), any());
            assertThrows(StorageException.class, () -> f.smb.stat(KEY));
            verify(f.next).openFile(anyString(), any(), any(), any(), any(), any());
        }
        try (var f = new Fixture()) {
            doThrow(expired()).when(f.first).openFile(anyString(), any(), any(), any(), any(), any());
            assertThrows(StorageException.class, () -> f.smb.initiate(KEY, "text/plain"));
            verifyNoInteractions(f.next);
        }
    }

    @Test void rangeResumesAtNextByteAndRejectsReplacement() throws Exception {
        for (boolean changed : List.of(false, true)) {
            try (var f = new Fixture()) {
                when(f.before.read(any(), eq(1L), anyInt(), anyInt())).thenAnswer(call -> {
                    call.<byte[]>getArgument(0)[0] = 'b';
                    return 1;
                });
                when(f.before.read(any(), eq(2L), anyInt(), anyInt())).thenThrow(expired());
                if (changed) when(f.after.getFileInformation().getInternalInformation().getIndexNumber()).thenReturn(43L);
                when(f.after.read(any(), eq(2L), anyInt(), anyInt())).thenAnswer(call -> {
                    call.<byte[]>getArgument(0)[call.<Integer>getArgument(2)] = 'c';
                    return 1;
                });
                try (var in = f.smb.open(KEY, 1, 2)) {
                    assertEquals('b', in.read());
                    if (changed) assertThrows(IOException.class, in::read);
                    else {
                        assertEquals('c', in.read());
                        assertEquals(-1, in.read());
                    }
                }
                verify(f.after).close();
            }
        }
    }

    @Test void waitingForCapacityTimesOutAndClosingReleasesPermit() throws Exception {
        try (var fixture = new Fixture()) {
            var client = mock(SMBClient.class);
            when(client.connect("nas", 445)).thenReturn(fixture.connection);
            try (var connections = new SmbConnections(() -> client, "nas", 445, "media", null,
                    1, java.time.Duration.ofMillis(500))) {
                try (var held = connections.acquire()) {
                    assertSame(fixture.first, held.disk());
                    assertThrows(StorageException.class, connections::acquire);
                }
                try (var reused = connections.acquire()) {
                    assertSame(fixture.first, reused.disk());
                }
                verify(client).connect("nas", 445);
            }
        }
    }

    @Test void stalledReconnectDoesNotBlockOldReadersAndHasOneLeader() throws Exception {
        try (var fixture = new Fixture(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = mock(SMBClient.class);
            var fresh = mock(SMBClient.class);
            when(old.connect("nas", 445)).thenReturn(fixture.connection);
            var entered = new CountDownLatch(1);
            var unblock = new CountDownLatch(1);
            when(fresh.connect("nas", 445)).thenAnswer(call -> {
                entered.countDown();
                assertTrue(unblock.await(5, TimeUnit.SECONDS));
                return fixture.replacement;
            });
            var clients = new ArrayDeque<>(List.of(old, fresh));
            try (var connections = new SmbConnections(clients::remove, "nas", 445, "media", null,
                    16, java.time.Duration.ofSeconds(5))) {
                var reader = connections.acquire();
                try (var failed = connections.acquire()) { failed.invalidate(expired()); }
                var waiting = new ArrayList<Future<DiskShare>>();
                for (int i = 0; i < 20; i++) waiting.add(workers.submit(() -> {
                    try (var active = connections.acquire()) { return active.disk(); }
                }));
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS));
                    workers.submit(reader::close).get(2, TimeUnit.SECONDS);
                    verify(old).close();
                } finally { unblock.countDown(); }
                for (var task : waiting) assertSame(fixture.next, task.get(5, TimeUnit.SECONDS));
                verify(fresh).connect("nas", 445);
            }
        }
    }

    @Test void lostRenameResponseDoesNotMarkPublishedHandleForDeletion() {
        try (var f = new Fixture()) {
            doThrow(expired()).when(f.before).rename(anyString(), eq(true));
            assertThrows(StorageException.class, () -> f.smb.put(KEY, "text/plain", new byte[0]));
            verify(f.before).deleteOnClose(); // only the initial temporary file
            verify(f.before).rename(anyString(), eq(true));
        }
    }

    @Test void closingDuringConnectWakesWaitersAndDisposesLateConnection() throws Exception {
        try (var f = new Fixture(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var client = mock(SMBClient.class);
            var entered = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            when(client.connect("nas", 445)).thenAnswer(call -> {
                entered.countDown();
                assertTrue(resume.await(5, TimeUnit.SECONDS));
                return f.connection;
            });
            var connections = new SmbConnections(() -> client, "nas", 445, "media", null,
                    2, java.time.Duration.ofSeconds(5));
            try {
                var waiter = workers.submit(connections::acquire);
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                connections.close();
                var error = assertThrows(ExecutionException.class, () -> waiter.get(1, TimeUnit.SECONDS));
                assertInstanceOf(IOException.class, error.getCause());
            } finally {
                resume.countDown();
                connections.close();
            }
            verify(client, timeout(3000)).close();
            verify(f.connection).close();
        }
    }

    @Test void refusesAnExternalObjectReplacedBetweenStatAndOpen() {
        var external = new ObjectKey("photos", "key", "movie.mp4");
        try (var f = new Fixture()) {
            var first = f.smb.stat(external).orElseThrow();
            when(f.before.getFileInformation().getInternalInformation().getIndexNumber()).thenReturn(100L);
            var changed = f.smb.stat(external).orElseThrow();
            assertEquals(first.size(), changed.size());
            assertNotEquals(first.etag(), changed.etag());
            assertThrows(ApiException.class, () -> f.smb.openVersion(external, 1, 3, first.etag()));
        }
    }

    @Test void positionalWritesUseOneRemoteFileAndPublishExclusively() throws Exception {
        var disk = mock(DiskShare.class);
        var session = mock(Session.class);
        var connection = mock(Connection.class);
        when(connection.isConnected()).thenReturn(true);
        when(connection.authenticate(any())).thenReturn(session);
        when(session.connectShare("media")).thenReturn(disk);
        when(disk.isConnected()).thenReturn(true);
        var directory = mock(Directory.class, RETURNS_DEEP_STUBS);
        when(disk.openDirectory(anyString(), any(), any(), any(), any(), any())).thenReturn(directory);
        var managed = new ObjectKey(KEY.bucket(), KEY.key(), null, "demo");
        String target = "app-demo\\ab\\" + managed.key();
        String tmp = target + ".upload";
        var file = mock(File.class, RETURNS_DEEP_STUBS);
        when(disk.openFile(eq(tmp), any(), any(), any(), any(), any())).thenReturn(file);
        byte[] remote = new byte[5];
        var barrier = new CyclicBarrier(2);
        when(file.write(any(byte[].class), anyLong(), anyInt(), anyInt())).thenAnswer(call -> {
            barrier.await(5, TimeUnit.SECONDS);
            int length = call.getArgument(3);
            System.arraycopy(call.getArgument(0), 0, remote, Math.toIntExact(call.<Long>getArgument(1)), length);
            return (long) length;
        });
        try (var clients = mockConstruction(SMBClient.class,
                (client, ctx) -> when(client.connect("nas", 445)).thenReturn(connection));
             var smb = provider("/")) {
            String id = smb.initiate(managed, "text/plain");
            var parts = concurrentParts(smb, managed, id);
            assertArrayEquals("abcde".getBytes(), remote);
            verify(disk, times(2)).openFile(eq(tmp), any(), any(), argThat(s -> !s.isEmpty()),
                    eq(SMB2CreateDisposition.FILE_OPEN), any());
            assertThrows(StorageException.class, () -> smb.complete(managed, id, parts));
            verify(file, never()).rename(anyString(), anyBoolean());
            when(file.getFileInformation().getStandardInformation().getEndOfFile()).thenReturn(5L);
            smb.complete(managed, id, parts);
            verify(file).rename(target, false);
            verify(disk, times(2)).openFile(eq(tmp), any(), any(), eq(Set.of()),
                    eq(SMB2CreateDisposition.FILE_OPEN), any());
            verify(clients.constructed().getFirst()).connect("nas", 445);
        }
    }

    private static List<StorageProvider.Part> concurrentParts(StorageProvider smb, ObjectKey key, String id)
            throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var tail = pool.submit(() -> smb.writePart(key, id, 2, 3, () -> new ByteArrayInputStream("de".getBytes()), 2));
            var head = pool.submit(() -> smb.writePart(key, id, 1, 0, () -> new ByteArrayInputStream("abc".getBytes()), 3));
            return List.of(new StorageProvider.Part(1, head.get(), 3), new StorageProvider.Part(2, tail.get(), 2));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RESTFS_TEST_SMB_HOST", matches = ".+")
    void liveShareRoundTrip() throws Exception {
        var env = System.getenv();
        var key = new ObjectKey("photos", ObjectKey.generate("test.txt", "text/plain"));
        try (var smb = new SmbStorageProvider(env.get("RESTFS_TEST_SMB_HOST"), 445,
                env.get("RESTFS_TEST_SMB_SHARE"), env.get("RESTFS_TEST_SMB_DOMAIN"),
                env.get("RESTFS_TEST_SMB_USER"), env.get("RESTFS_TEST_SMB_PASSWORD"),
                env.get("RESTFS_TEST_SMB_ROOT"), Map.of("photos", ""), false)) {
            String id = smb.initiate(key, "text/plain");
            try {
                var parts = concurrentParts(smb, key, id);
                assertTrue(smb.stat(key).isEmpty());
                smb.complete(key, id, parts);
                assertEquals(5, smb.stat(key).orElseThrow().size());
                try (var in = smb.open(key, 1, 3)) { assertArrayEquals("bcd".getBytes(), in.readAllBytes()); }
            } finally {
                smb.abort(key, id);
                smb.delete(key);
            }
        }
    }
}
