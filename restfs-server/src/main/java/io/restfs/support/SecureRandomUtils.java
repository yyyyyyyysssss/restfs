package io.restfs.support;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

public final class SecureRandomUtils {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private SecureRandomUtils() {}

    /** 16 random bytes encoded as 22 case-sensitive URL-safe characters. */
    public static String newId() {
        return URL_ENCODER.encodeToString(randomBytes());
    }

    /** Lowercase keys also work on case-insensitive filesystems. */
    public static String newObjectKey() {
        return HexFormat.of().formatHex(randomBytes());
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
