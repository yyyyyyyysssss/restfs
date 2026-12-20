package io.restfs.auth;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.time.Instant;
import java.util.Date;
import java.util.Map;

/** Local signing for trusted backends. Never ship AppSecret to a browser. */
public final class AppTokens {
    public enum Type {
        APP("restfs-api", 3600), UPLOAD("restfs-upload", 3600), DOWNLOAD("restfs-download", 604800);

        final String audience;
        final int maxSeconds;
        Type(String audience, int maxSeconds) {
            this.audience = audience;
            this.maxSeconds = maxSeconds;
        }
    }

    private AppTokens() {}

    public static String sign(String appId, String secret, Type type, int seconds, Map<String, ?> claims) {
        return sign(appId, AppSecrets.key(secret), type, Instant.now(), seconds, claims);
    }

    static String sign(String appId, byte[] key, Type type, Instant now, int seconds, Map<String, ?> claims) {
        if (seconds < 1 || seconds > type.maxSeconds) throw new IllegalArgumentException("Invalid token lifetime");
        var payload = new JWTClaimsSet.Builder();
        claims.forEach(payload::claim);
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT)
                .keyID(appId).build(), payload.issuer(appId).audience(type.audience).claim("type", type.name())
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(seconds))).build());
        try {
            token.sign(new MACSigner(key));
            return token.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Signing failed", ex);
        }
    }
}
