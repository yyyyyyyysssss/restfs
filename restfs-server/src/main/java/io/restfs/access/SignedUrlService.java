package io.restfs.access;

import io.restfs.api.ApiException;
import io.restfs.auth.Access;
import io.restfs.file.FileObject;
import io.restfs.file.FileService;
import io.restfs.image.ThumbnailRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Service
@RequiredArgsConstructor
public class SignedUrlService {
    private final FileService files;

    public record Link(String url, Instant expiresAt) {}

    public Link create(String id, int seconds, ThumbnailRequest variant) {
        files.get(id);
        if (seconds < 1 || seconds > 604800) throw ApiException.invalid("Invalid expiration");
        var now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String token = Access.current().downloadToken(id, variant == null ? "*" : variant.scope(), now, seconds);
        String query = variant == null ? "" : variant.query();
        return new Link(files.url("signed/" + token + query), now.plusSeconds(seconds));
    }

    public FileObject verify(ThumbnailRequest variant) {
        return files.get(Access.current().signedFile(variant == null ? null : variant.scope()));
    }
}
