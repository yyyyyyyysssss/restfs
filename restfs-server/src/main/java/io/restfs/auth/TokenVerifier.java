package io.restfs.auth;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;

import java.text.ParseException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import com.nimbusds.jose.util.Base64URL;

import static io.restfs.auth.Access.*;
import static io.restfs.auth.AppTokens.Type;

@Component
@RequiredArgsConstructor
final class TokenVerifier {
    private static final Pattern JWT = Pattern.compile("[A-Za-z0-9_-]{1,512}[.][A-Za-z0-9_-]+[.][A-Za-z0-9_-]{43}");
    private static final Pattern APP_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final AppRegistry registry;

    record Verified(Access access, Type type, JWTClaimsSet claims) {}

    Verified verify(String token) {
        if (token.length() > 4096 || !JWT.matcher(token).matches())
            throw invalid();
        try {
            var jwt = SignedJWT.parse(token);
            var header = jwt.getHeader();
            String id = header.getKeyID();
            if (!JWSAlgorithm.HS256.equals(header.getAlgorithm()) || !JOSEObjectType.JWT.equals(header.getType())
                    || !header.getIncludedParams().equals(Set.of("alg", "typ", "kid"))
                    || id == null || !APP_ID.matcher(id).matches()) throw invalid();
            var app = registry.get(id);
            if (!jwt.verify(new MACVerifier(app.secret()))
                    || !Base64URL.encode(jwt.getSignature().decode()).equals(jwt.getSignature())) throw invalid();
            var c = jwt.getJWTClaimsSet();
            Type type = Type.valueOf(required(c, "type"));
            var now = Instant.now();
            if (!id.equals(c.getIssuer()) || !List.of(type.audience).equals(c.getAudience())
                    || c.getIssueTime() == null || c.getExpirationTime() == null
                    || c.getNotBeforeTime() != null && c.getNotBeforeTime().toInstant().isAfter(now)) throw invalid();
            var issued = c.getIssueTime().toInstant();
            var expires = c.getExpirationTime().toInstant();
            if (issued.isAfter(now.plusSeconds(30)) || !expires.isAfter(now) || !expires.isAfter(issued)
                    || expires.isAfter(issued.plusSeconds(type.maxSeconds))) throw invalid();
            Grant grant = null;
            if (type == Type.UPLOAD) {
                String jti = required(c, "jti");
                String subject = required(c, "sub");
                var mode = Mode.valueOf(required(c, "mode"));
                String uploadId = c.getStringClaim("uploadId");
                if (uploadId != null && (mode != Mode.MULTIPART || !uploadId.matches("[A-Za-z0-9_-]{22}"))) throw invalid();
                if (!(c.getClaim("maxSize") instanceof Long limit) || limit <= 0) throw invalid();
                if (c.getClaim("storageId") != null || c.getClaim("bucket") != null) throw invalid();
                String space = c.getStringClaim("space");
                if (space == null) space = "default";
                if (!space.matches("[a-z][a-z0-9_-]{0,63}")) throw invalid();
                grant = new Grant(DigestUtils.sha256Hex("grant " + id + ":" + jti), subject, mode,
                        space, limit,
                        c.getStringClaim("contentType"), uploadId,
                        c.getClaim("visibility") == null ? io.restfs.file.FileVisibility.PRIVATE
                                : io.restfs.file.FileVisibility.valueOf(required(c, "visibility")), expires);
            }
            return new Verified(new Access(app, grant), type, c);
        } catch (ParseException | JOSEException | IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static String required(JWTClaimsSet c, String key) throws ParseException {
        String value = c.getStringClaim(key);
        if (value == null || value.isBlank() || value.length() > 128) throw invalid();
        return value;
    }
}
