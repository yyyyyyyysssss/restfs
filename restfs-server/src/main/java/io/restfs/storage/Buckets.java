package io.restfs.storage;

import org.springframework.stereotype.Component;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public record Buckets(StorageRegistry registry) {
    public Set<String> names() {
        return registry.bucketMap().values().stream().flatMap(java.util.Collection::stream).collect(Collectors.toSet());
    }

    public String resolve(String requested) {
        return registry.bucket(registry.defaultStorageId(), requested);
    }
}
