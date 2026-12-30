package io.restfs.storage;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ImpersonationLevel;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.share.NamedPipe;
import com.hierynomus.smbj.share.PipeShare;
import com.rapid7.client.dcerpc.Interface;
import com.rapid7.client.dcerpc.mssrvs.ServerService;
import com.rapid7.client.dcerpc.mssrvs.dto.NetShareInfo1;
import com.rapid7.client.dcerpc.transport.RPCTransport;
import io.restfs.api.ApiException;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.Semaphore;

/** One short-lived authenticated IPC session per explicit discovery, independent of active transfers. */
final class SmbShares {
    private static final Semaphore slots = new Semaphore(8);

    static List<String> discover(StorageFactory.Settings s, int port) {
        if (!slots.tryAcquire()) throw ApiException.conflict("Too many active SMB discovery requests");
        try (var client = new SMBClient(SmbStorageProvider.config(Boolean.TRUE.equals(s.signingRequired())));
             var connection = client.connect(StorageFactory.normalizeHost(s.host()), port);
             var session = connection.authenticate(new AuthenticationContext(s.username(), s.password().toCharArray(),
                     Objects.toString(s.domain(), "")))) {
            if (session.isGuest()) throw new IOException("Unexpected SMB guest session");
            var ipc = (PipeShare) session.connectShare("IPC$");
            try (var pipe = ipc.open("srvsvc", SMB2ImpersonationLevel.Impersonation,
                    EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE), Set.of(),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                    SMB2CreateDisposition.FILE_OPEN, Set.of())) {
                var rpc = new PipeTransport(pipe);
                rpc.bind(Interface.SRVSVC_V3_0, Interface.NDR_32BIT_V2);
                return visible(new ServerService(rpc).getShares1());
            }
        } catch (IOException | RuntimeException e) {
            throw new StorageException("Unable to list SMB shares", e);
        } finally {
            slots.release();
        }
    }

    static List<String> visible(List<NetShareInfo1> shares) {
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var entry : shares) {
            var name = entry.getNetName();
            // STYPE_DISKTREE only. Exclude special shares, printers, IPC and hidden names.
            if (entry.getType() == 0 && name != null && !name.startsWith(".") && !name.endsWith("$")
                    && SmbStorageProvider.validShare(name)) names.add(name);
        }
        return List.copyOf(names);
    }

    // Use SMBJ's native named pipe API with the DCE/RPC codec.
    private static final class PipeTransport extends RPCTransport {
        private final NamedPipe pipe;
        PipeTransport(NamedPipe pipe) { this.pipe = pipe; }
        @Override public int transact(byte[] out, byte[] in) { return pipe.transact(out, in); }
        @Override public int read(byte[] in) { return pipe.read(in); }
        @Override public void write(byte[] out) throws IOException {
            if (pipe.write(out) != out.length) throw new IOException("Incomplete SMB pipe write");
        }
    }
}
