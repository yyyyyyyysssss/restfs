package io.restfs.sdk;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

final class TokenSigner {
    private final String id;
    private final byte[] key;
    private volatile Cached cached;

    private record Cached(String value, long refreshAt) {}

    TokenSigner(String id, String secret) {
        if (id == null || !id.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid appId");
        this.id = id;
        key = Base64.getUrlDecoder().decode(Objects.requireNonNull(secret));
        if (key.length != 32) throw new IllegalArgumentException("Invalid appSecret");
    }

    String app() {
        var entry = cached;
        if (entry != null && entry.refreshAt > Instant.now().getEpochSecond()) return entry.value;
        synchronized (this) {
            if (cached == entry) {
                var now = Instant.now();
                cached = new Cached(sign("APP", "restfs-api", new JWTClaimsSet.Builder(), now, 3600),
                        now.getEpochSecond() + 3540);
            }
            return cached.value;
        }
    }

    synchronized void invalidate(String old) {
        if (cached != null && cached.value.equals(old)) cached = null;
    }

    String download(String fileId, String scope, Duration ttl) {
        return sign("DOWNLOAD", "restfs-download", new JWTClaimsSet.Builder()
                .subject(fileId).claim("scope", scope), Instant.now(), ttl.toSeconds());
    }

    UploadGrant grant(String endpoint, GrantOptions options) {
        if (options.mode() == null || options.storageId() == null || options.bucket() == null
                || options.maxSize() <= 0 || options.subject() == null || options.subject().isBlank()
                || options.subject().length() > 128 || options.uploadId() != null
                && (options.grantId() == null || options.mode() != UploadMode.MULTIPART))
            throw new IllegalArgumentException("Invalid grant scope");
        String grant = options.grantId() == null ? UUID.randomUUID().toString() : options.grantId();
        if (grant.isBlank() || grant.length() > 128) throw new IllegalArgumentException("Invalid grantId");
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var claims = new JWTClaimsSet.Builder().subject(options.subject()).jwtID(grant)
                .claim("mode", options.mode().name()).claim("bucket", options.bucket())
                .claim("storageId", options.storageId()).claim("maxSize", options.maxSize());
        if (options.contentType() != null) claims.claim("contentType", options.contentType());
        if (options.uploadId() != null) claims.claim("uploadId", options.uploadId());
        long ttl = options.expiresIn().toSeconds();
        return new UploadGrant(sign("UPLOAD", "restfs-upload", claims, now, ttl), grant, endpoint,
                options.bucket(), options.storageId(), options.mode(), options.maxSize(),
                now.plusSeconds(ttl).toString(), options.uploadId());
    }

    private String sign(String type, String audience, JWTClaimsSet.Builder claims, Instant now, long seconds) {
        if (seconds < 1 || seconds > (type.equals("DOWNLOAD") ? 604800 : 3600))
            throw new IllegalArgumentException("Invalid token lifetime");
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).keyID(id).build(),
                claims.issuer(id).audience(audience).claim("type", type).issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(seconds))).build());
        try {
            jwt.sign(new MACSigner(key));
            return jwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Cannot sign token", ex);
        }
    }
}
