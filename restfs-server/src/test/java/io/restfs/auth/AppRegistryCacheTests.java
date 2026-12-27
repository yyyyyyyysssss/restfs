package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.file.FileVisibility;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AppRegistryCacheTests {
    @Test void cacheExpiryReloadsRemoteChanges() throws Exception {
        var records = mock(AppMapper.class);
        var bindings = mock(AppSpaceMapper.class);
        var master = "A".repeat(43);
        var enabled = new App("demo", "Demo", AppSecrets.encrypt(master, "demo", AppSecrets.generate()),
                "READ", FileVisibility.PRIVATE, 1024L, AppRegistry.Status.ACTIVE, AppRegistry.WebdavMode.OFF);
        when(records.selectById("demo")).thenReturn(enabled);
        when(bindings.locations("demo")).thenReturn(List.of(new AppSpace("demo", "LOCAL", "files", "default")));
        var cached = new AppRegistry(records, bindings, master, Duration.ofSeconds(30));
        var uncached = new AppRegistry(records, bindings, master, Duration.ZERO);
        var first = cached.get("demo");
        uncached.get("demo");
        var disabled = new App();
        disabled.setStatus(AppRegistry.Status.DISABLED);
        when(records.selectById("demo")).thenReturn(disabled);
        assertSame(first, cached.get("demo"));
        assertThrows(ApiException.class, () -> uncached.get("demo"));
        cached.invalidate("demo");
        assertThrows(ApiException.class, () -> cached.get("demo"));
    }
}
