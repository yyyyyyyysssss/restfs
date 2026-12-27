package io.restfs.storage;

import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.*;
import com.rapid7.client.dcerpc.mssrvs.dto.NetShareInfo1;
import io.restfs.api.ApiException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SmbShareTests {
    private final StorageFactory factory = new StorageFactory(".", "127.0.0.1");
    private final StorageFactory.Settings settings = new ObjectMapper().convertValue(Map.of(
            "host", "127.0.0.1", "port", 1445, "username", "reader", "password", "test",
            "buckets", List.of("media", "albums"), "folders", Map.of("albums", "家庭相册"),
            "root", "/"), StorageFactory.Settings.class);

    @Test void storedPasswordNeverFollowsAChangedDiscoveryDestination() {
        var json = new ObjectMapper();
        var data = new HashMap<String, Object>(Map.of("host", "127.0.0.1", "port", 1445, "username", "reader"));
        var edit = json.convertValue(data, StorageFactory.Settings.class);
        assertEquals("test", edit.merge(StorageType.SMB, settings).password());
        for (String field : List.of("host", "port", "username", "domain")) {
            var changed = new HashMap<>(data);
            changed.put(field, field.equals("port") ? 445 : "other");
            var moved = json.convertValue(changed, StorageFactory.Settings.class);
            assertNull(moved.merge(StorageType.SMB, settings).password());
        }
    }

    @Test void guestDiscoveryIsRejectedAndClosesTheConnection() throws Exception {
        var connection = mock(Connection.class);
        var session = mock(Session.class);
        when(connection.authenticate(any())).thenReturn(session);
        when(session.isGuest()).thenReturn(true);
        try (var clients = mockConstruction(SMBClient.class,
                (c, ctx) -> when(c.connect("127.0.0.1", 1445)).thenReturn(connection))) {
            assertThrows(StorageException.class, () -> factory.smbShares(settings));
            verify(session, never()).connectShare(anyString());
            verify(connection).close();
            verify(clients.constructed().getFirst()).close();
        }
    }

    @Test void onlyVisibleDiskSharesAreOffered() {
        var shares = List.of(new NetShareInfo1("media", 0, ""), new NetShareInfo1("MEDIA", 0, ""),
                new NetShareInfo1("hidden$", 0, ""), new NetShareInfo1("IPC$", 3, ""),
                new NetShareInfo1("printer", 1, ""), new NetShareInfo1("special", Integer.MIN_VALUE, ""),
                new NetShareInfo1("bad/name", 0, ""), new NetShareInfo1("家庭相册", 0, ""));
        assertEquals(List.of("media", "家庭相册"), SmbShares.visible(shares));
    }

    @Test void discoveryUsesAuthenticatedPipeAndDecodesLevelOneShares() throws Exception {
        var connection = mock(Connection.class);
        var session = mock(Session.class);
        var ipc = mock(PipeShare.class);
        var pipe = mock(NamedPipe.class);
        when(connection.authenticate(any())).thenReturn(session);
        when(session.connectShare("IPC$")).thenReturn(ipc);
        when(ipc.open(eq("srvsvc"), any(), any(), any(), any(), any(), any())).thenReturn(pipe);
        when(pipe.transact(any(), any())).thenAnswer(call -> {
            byte[] request = call.getArgument(0);
            var out = ByteBuffer.wrap(call.<byte[]>getArgument(1)).order(ByteOrder.LITTLE_ENDIAN);
            boolean bind = request[2] == 11;
            out.put(request, 0, 16).put(2, (byte) (bind ? 12 : 2));
            if (bind) {
                out.putShort((short) 4096).putShort((short) 4096);
            } else {
                assertEquals(15, request[22]); // NetrShareEnum
                out.putInt(0).putInt(0);
                // NDR level, discriminant, container, count, array pointer and conformance.
                out.putInt(1).putInt(1).putInt(1).putInt(1).putInt(2).putInt(1);
                out.putInt(3).putInt(0).putInt(0); // name pointer, disk type, no remark
                out.putInt(6).putInt(0).putInt(6).put("media\0".getBytes(StandardCharsets.UTF_16LE));
                out.putInt(1).putInt(0).putInt(0); // total, no resume handle, success
                out.putInt(16, out.position() - 24);
            }
            out.putShort(8, (short) out.position());
            return out.position();
        });
        try (var clients = mockConstruction(SMBClient.class,
                (c, ctx) -> when(c.connect("127.0.0.1", 1445)).thenReturn(connection))) {
            assertEquals(List.of("media"), factory.smbShares(settings));
            verify(pipe).close();
            verify(session).close();
            verify(clients.constructed().getFirst()).close();
        }
    }

    @Test void selectedSharesAreIsolatedAndReopeningNeverEnumerates() throws Exception {
        var sessions = new ArrayList<Session>();
        var disks = new ArrayList<DiskShare>();
        try (var clients = mockConstruction(SMBClient.class, (client, ctx) -> {
            var connection = mock(Connection.class);
            var session = mock(Session.class);
            var disk = mock(DiskShare.class);
            sessions.add(session);
            disks.add(disk);
            when(client.connect("127.0.0.1", 1445)).thenReturn(connection);
            when(connection.isConnected()).thenReturn(true);
            when(connection.authenticate(any())).thenReturn(session);
            when(session.connectShare(anyString())).thenReturn(disk);
            when(disk.isConnected()).thenReturn(true);
            var file = mock(File.class, RETURNS_DEEP_STUBS);
            when(disk.openFile(anyString(), any(), any(), any(), any(), any())).thenReturn(file);
        }); var storage = factory.create("nas", StorageType.SMB, settings)) {
            factory.probe(storage, settings);
            assertEquals(2, clients.constructed().size());
            verify(sessions.get(0)).connectShare("media");
            verify(sessions.get(1)).connectShare("家庭相册");
            for (var session : sessions) verify(session, never()).connectShare("IPC$");
            storage.stat(new ObjectKey("albums", "key", "movie.mp4"));
            verify(disks.get(1)).openFile(eq("movie.mp4"), any(), any(), any(), any(), any());
            verify(disks.get(0), never()).openFile(any(), any(), any(), any(), any(), any());
            assertThrows(ApiException.class, () -> storage.stat(new ObjectKey("other", "key", "movie.mp4")));
        }
    }
}
