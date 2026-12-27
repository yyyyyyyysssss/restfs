package io.restfs.auth;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** JDK-only provisioning tool. Never send the master key to applications. */
public final class AppSecrets {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private AppSecrets() {}

    private static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    static String generate() {
        return ENCODER.encodeToString(random(32));
    }

    static String generateDavPassword() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        var password = new StringBuilder(24);
        for (int i = 0; i < 24; i++) password.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        return password.toString();
    }

    static byte[] key(String encoded) {
        if (encoded == null || !encoded.matches("[A-Za-z0-9_-]{43}"))
            throw new IllegalArgumentException("Expected a 32-byte Base64URL key. Check RESTFS_MASTER_KEY");
        byte[] value = Base64.getUrlDecoder().decode(encoded);
        if (!ENCODER.encodeToString(value).equals(encoded)) throw new IllegalArgumentException("Noncanonical key");
        return value;
    }

    private static Cipher cipher(int mode, byte[] master, String appId, byte[] iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(master, "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(appId.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    public static String encrypt(String master, String appId, String secret) throws GeneralSecurityException {
        return encrypt(key(master), appId, secret);
    }

    static String encrypt(byte[] master, String appId, String secret) throws GeneralSecurityException {
        byte[] iv = random(12);
        byte[] data = cipher(Cipher.ENCRYPT_MODE, master, appId, iv).doFinal(key(secret));
        return ENCODER.encodeToString(ByteBuffer.allocate(iv.length + data.length).put(iv).put(data).array());
    }

    static byte[] decrypt(byte[] master, String appId, String ciphertext) throws GeneralSecurityException {
        byte[] blob = Base64.getUrlDecoder().decode(ciphertext);
        if (blob.length != 60) throw new GeneralSecurityException("Invalid secret envelope");
        byte[] iv = new byte[12];
        ByteBuffer.wrap(blob).get(iv);
        return cipher(Cipher.DECRYPT_MODE, master, appId, iv).doFinal(blob, 12, blob.length - 12);
    }

    public static String seal(String master, String context, byte[] payload) throws GeneralSecurityException {
        byte[] iv = random(12);
        byte[] data = cipher(Cipher.ENCRYPT_MODE, key(master), context, iv).doFinal(payload);
        return ENCODER.encodeToString(ByteBuffer.allocate(iv.length + data.length).put(iv).put(data).array());
    }

    public static byte[] unseal(String master, String context, String encoded) throws GeneralSecurityException {
        byte[] blob = Base64.getUrlDecoder().decode(encoded);
        if (blob.length < 28) throw new GeneralSecurityException("Invalid storage configuration");
        return cipher(Cipher.DECRYPT_MODE, key(master), context, java.util.Arrays.copyOf(blob, 12))
                .doFinal(blob, 12, blob.length - 12);
    }

    public static void main(String[] args) throws GeneralSecurityException {
        if (args.length == 1 && (args[0].equals("--master") || args[0].equals("--admin-token"))) {
            System.out.println(generate());
            return;
        }
        if (args.length != 3 || !args[0].matches("[a-zA-Z0-9_-]{1,64}")
                || !args[1].matches("[a-zA-Z0-9_.-]{1,128}") || !args[2].matches("[a-zA-Z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Usage: --master OR --admin-token OR appId bucket storageId");
        String secret = generate();
        String encrypted = encrypt(System.getenv("RESTFS_MASTER_KEY"), args[0], secret);
        System.out.println("AppSecret (store securely): " + secret);
        System.out.printf("INSERT INTO app (app_id,app_name,secret_ciphertext,permissions,max_size) "
                + "VALUES ('%s','%s','%s','UPLOAD,READ,GRANT,SIGN,CHECK',10737418240);%n", args[0], args[0], encrypted);
        System.out.printf("INSERT INTO app_space (app_id,storage_id,bucket_name,space_code) "
                + "VALUES ('%s','%s','%s','default');%n",args[0],args[2],args[1]);
    }
}
