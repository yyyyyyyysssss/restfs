package io.restfs.storage;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.protocol.transport.TransportException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** One multiplexed connection per generation. No connect, logoff or close under the state lock. */
@Slf4j
final class SmbConnections implements AutoCloseable {
    private final Supplier<SMBClient> clients;
    private final String host, shareName;
    private final int port;
    private final AuthenticationContext auth;
    private final Semaphore slots;
    private final long timeoutNanos;
    private Generation current;
    private CompletableFuture<Void> connecting;
    private boolean closed;

    SmbConnections(Supplier<SMBClient> clients, String host, int port, String shareName,
                   AuthenticationContext auth, int limit, Duration timeout) {
        this(clients, host, port, shareName, auth, new Semaphore(limit, true), timeout);
    }

    SmbConnections(Supplier<SMBClient> clients, String host, int port, String shareName,
                   AuthenticationContext auth, Semaphore slots, Duration timeout) {
        this.clients = clients;
        this.host = host;
        this.port = port;
        this.shareName = shareName;
        this.auth = auth;
        this.slots = slots;
        timeoutNanos = timeout.toNanos();
    }

    private static final class Generation {
        final SMBClient client;
        Connection connection;
        Session session;
        DiskShare disk;
        int users;
        boolean renewTree;

        Generation(SMBClient client) { this.client = client; }

        void dispose() {
            if (session != null && connection.isConnected()) release(session);
            if (connection != null) release(connection);
            release(client);
        }
    }

    private static void release(AutoCloseable resource) {
        try { resource.close(); }
        catch (Exception failure) { log.debug("SMB cleanup failed error={}", failure.getClass().getSimpleName()); }
    }

    Lease acquire() throws IOException {
        long deadline = System.nanoTime() + timeoutNanos;
        boolean acquired = false;
        try {
            if (!slots.tryAcquire(timeoutNanos, TimeUnit.NANOSECONDS)) throw new TimeoutException();
            acquired = true;
            while (true) {
                CompletableFuture<Void> ready;
                synchronized (this) {
                    if (closed) throw new IOException("SMB storage closed");
                    if (current != null && !current.renewTree && current.disk.isConnected()
                            && current.connection.isConnected()) {
                        current.users++;
                        acquired = false; // the lease owns the permit now
                        return new Lease(current);
                    }
                    if (connecting == null) {
                        var old = current;
                        boolean idle = old != null && old.users == 0;
                        boolean reuse = idle && old.connection.isConnected();
                        // SMBClient pools by host and port. A fresh client isolates retired TCP connections.
                        var next = reuse ? old : new Generation(clients.get());
                        current = null;
                        var pending = new CompletableFuture<Void>();
                        connecting = pending;
                        Thread.startVirtualThread(() -> establish(next, idle && !reuse ? old : null, pending));
                    }
                    ready = connecting;
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new TimeoutException();
                ready.get(remaining, TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for SMB", e);
        } catch (TimeoutException e) {
            throw new StorageException("Timed out waiting for SMB capacity or connection", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            throw new IOException("SMB connection failed", e.getCause());
        } finally {
            if (acquired) slots.release();
        }
    }

    private void establish(Generation next, Generation stale, CompletableFuture<Void> pending) {
        boolean installed = false;
        try {
            if (next.session == null) {
                next.connection = next.client.connect(host, port);
                next.session = next.connection.authenticate(auth);
                if (next.session.isGuest()) throw new IOException("Unexpected SMB guest session");
            } else {
                release(next.disk);
            }
            var disk = (DiskShare) next.session.connectShare(shareName);
            if (disk == next.disk || !disk.isConnected() || !next.connection.isConnected())
                throw new SocketException("SMB connection unavailable");
            next.disk = disk;
            next.renewTree = false;
            synchronized (this) {
                if (closed) throw new IOException("SMB storage closed");
                current = next;
                installed = true;
                connecting = null;
            }
            pending.complete(null);
        } catch (Throwable failure) {
            synchronized (this) { connecting = null; }
            pending.completeExceptionally(failure);
        } finally {
            if (!installed) next.dispose();
            if (stale != null) stale.dispose();
        }
    }

    final class Lease implements AutoCloseable {
        private final Generation owner;
        private boolean released;

        private Lease(Generation owner) { this.owner = owner; }
        DiskShare disk() { return owner.disk; }

        void invalidate(Throwable cause) {
            synchronized (SmbConnections.this) {
                if (owner != current || released) return;
                if (cause instanceof SMBApiException api && api.getStatus() == NtStatus.STATUS_NETWORK_NAME_DELETED
                        && owner.users == 1 && owner.connection.isConnected()) {
                    owner.renewTree = true;
                } else current = null;
            }
        }

        @Override public void close() {
            boolean dispose;
            synchronized (SmbConnections.this) {
                if (released) return;
                released = true;
                dispose = --owner.users == 0 && owner != current;
            }
            slots.release();
            if (dispose) owner.dispose();
        }
    }

    static boolean transientFailure(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SMBApiException api) return switch (api.getStatus()) {
                case STATUS_NETWORK_NAME_DELETED, STATUS_USER_SESSION_DELETED, STATUS_NETWORK_SESSION_EXPIRED,
                     STATUS_CONNECTION_DISCONNECTED, STATUS_CONNECTION_RESET, STATUS_IO_TIMEOUT, STATUS_TIMEOUT -> true;
                default -> false;
            };
            if (t instanceof TransportException || t instanceof SocketException || t instanceof SocketTimeoutException)
                return true;
        }
        return false;
    }

    @Override public void close() {
        Generation idle;
        synchronized (this) {
            if (closed) return;
            closed = true;
            idle = current != null && current.users == 0 ? current : null;
            current = null;
            if (connecting != null) connecting.completeExceptionally(new IOException("SMB storage closed"));
        }
        if (idle != null) idle.dispose();
    }
}
