package io.orbit.common.infrastructure;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class Pbkdf2PasswordHasher {
    private static final String ALGORITHM = "PBKDF2WithHmacSHA512";
    private static final int SALT_BYTES = 16;
    private static final int HASH_BITS = 256;
    private static final int ITERATIONS = 100_000;
    private static final HexFormat UPPER_HEX = HexFormat.of().withUpperCase();

    private final SecureRandom secureRandom = new SecureRandom();

    public String hash(String password) {
        byte[] salt = new byte[SALT_BYTES];
        secureRandom.nextBytes(salt);
        return hashWithSalt(password, salt);
    }

    public String hashWithSalt(String password, byte[] salt) {
        byte[] derived = derive(password, salt);
        return UPPER_HEX.formatHex(derived) + "-" + UPPER_HEX.formatHex(salt);
    }

    public boolean verify(String password, String encodedHash) {
        if (password == null || encodedHash == null) {
            return false;
        }
        String[] parts = encodedHash.split("-");
        if (parts.length != 2) {
            return false;
        }
        try {
            byte[] expectedHash = HexFormat.of().parseHex(parts[0]);
            byte[] salt = HexFormat.of().parseHex(parts[1]);
            byte[] actualHash = derive(password, salt);
            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static byte[] derive(String password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, HASH_BITS);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance(ALGORITHM);
            return skf.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PBKDF2WithHmacSHA512 unavailable in JVM.", ex);
        } finally {
            spec.clearPassword();
        }
    }
}
