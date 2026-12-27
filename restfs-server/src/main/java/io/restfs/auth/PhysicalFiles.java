package io.restfs.auth;

import io.restfs.api.ApiException;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
final class PhysicalFiles {
    // Serialize overlapping physical writes, including changes to both ends of a rename.
    record Target(String id, String bucket, String path) {}
    private final Set<Target> busy = new HashSet<>();

    private static boolean overlaps(Target a, Target b) {
        if (!a.id.equals(b.id) || !a.bucket.equals(b.bucket)) return false;
        String shortPath = a.path.length() <= b.path.length() ? a.path : b.path;
        String longPath = a.path.length() <= b.path.length() ? b.path : a.path;
        int n = shortPath.length();
        return longPath.regionMatches(true, 0, shortPath, 0, n)
                && (longPath.length() == n || longPath.charAt(n) == '/');
    }

    <T> T exclusive(Target target, java.util.function.Supplier<T> operation) {
        return exclusive(List.of(target), operation);
    }

    <T> T exclusive(List<Target> targets, java.util.function.Supplier<T> operation) {
        synchronized (busy) {
            for (var target : targets) {
                if (busy.stream().anyMatch(other -> overlaps(target, other)))
                    throw ApiException.conflict("File operation in progress");
            }
            busy.addAll(targets);
        }
        try { return operation.get(); }
        finally { synchronized (busy) { busy.removeAll(targets); } }
    }
}
