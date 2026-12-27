package io.restfs.storage;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/storages")
@RequiredArgsConstructor
class StorageAdminController {
    private final StorageRegistry registry;
    private final DirectDownloadProbes probes;

    @PostMapping("/smb-shares")
    List<String> smbShares(@RequestBody StorageRegistry.Input input) { return registry.smbShares(input); }

    @PostMapping("/test-direct")
    DirectDownloadProbes.Ticket direct(@RequestBody StorageRegistry.Input input) {
        return probes.start(input);
    }

    @PostMapping("/test-direct/{id}/finish")
    void finish(@PathVariable String id) { probes.finish(id); }

    @GetMapping
    List<StorageRegistry.View> list() { return registry.list(); }

    @PostMapping("/test")
    Map<String,Long> test(@RequestBody StorageRegistry.Input input) {
        long start = System.nanoTime();
        registry.test(input);
        return Map.of("latency", (System.nanoTime() - start) / 1_000_000);
    }

    @PostMapping
    Map<String,String> save(@RequestBody StorageRegistry.Input input) {
        registry.save(input);
        return Map.of("storageId", input.storageId());
    }

    @PostMapping("/{id}/{action}")
    void change(@PathVariable String id, @PathVariable String action, @RequestParam long version) {
        registry.change(id, version, action);
    }

    @ExceptionHandler(StorageException.class)
    @ResponseStatus(org.springframework.http.HttpStatus.BAD_GATEWAY)
    Map<String,String> failed(StorageException error) {
        if (error instanceof WebDavStorageProvider.ProbeFailure)
            return Map.of("code", "STORAGE_TEST_FAILED", "message", error.getMessage());
        return Map.of("code", "STORAGE_TEST_FAILED", "message", "Check storage address, credentials, bucket and permissions");
    }
}
