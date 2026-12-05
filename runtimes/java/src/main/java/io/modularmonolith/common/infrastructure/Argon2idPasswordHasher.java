package io.modularmonolith.common.infrastructure;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

public final class Argon2idPasswordHasher {
    private static final int ARGON2_VERSION = Argon2Parameters.ARGON2_VERSION_13; // 19
    private static final int ARGON2_MEMORY_KIB = 19_456;
    private static final int ARGON2_ITERATIONS = 2;
    private static final int ARGON2_PARALLELISM = 1;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;
    private static final String CANONICAL_PREFIX = "$argon2id$v=19$m=19456,t=2,p=1$";

    private static final String LEGACY_PBKDF2_ALG = "PBKDF2WithHmacSHA512";
    private static final int LEGACY_PBKDF2_ITERATIONS = 100_000;
    private static final int LEGACY_PBKDF2_BITS = 256;

    // Canonical dummy hash used to equalize work when a user account is not found during login.
    private static final String DUMMY_HASH =
            "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY";

    private static final Base64.Encoder B64_NO_PAD = Base64.getEncoder().withoutPadding();
    private static final Base64.Decoder B64_DECODER = Base64.getDecoder();

    private final SecureRandom secureRandom = new SecureRandom();

    public String hash(String password) {
        byte[] salt = new byte[SALT_BYTES];
        secureRandom.nextBytes(salt);
        return hashWithSalt(password, salt);
    }

    public String hashWithSalt(String password, byte[] salt) {
        byte[] derived = deriveArgon2id(
                password, salt, ARGON2_VERSION, ARGON2_MEMORY_KIB, ARGON2_ITERATIONS, ARGON2_PARALLELISM, HASH_BYTES);
        return CANONICAL_PREFIX + B64_NO_PAD.encodeToString(salt) + "$" + B64_NO_PAD.encodeToString(derived);
    }

    public boolean verify(String password, String encodedHash) {
        if (password == null || encodedHash == null || encodedHash.isBlank()) {
            return false;
        }
        if (encodedHash.startsWith("$argon2id$")) {
            return verifyArgon2id(password, encodedHash);
        }
        return verifyLegacyPbkdf2(password, encodedHash);
    }

    public boolean needsRehash(String encodedHash) {
        if (encodedHash == null || !encodedHash.startsWith(CANONICAL_PREFIX)) {
            return true;
        }
        return false;
    }

    public void verifyDummy(String password) {
        verifyArgon2id(password != null ? password : "", DUMMY_HASH);
    }

    private static boolean verifyArgon2id(String password, String phc) {
        String[] parts = phc.split("\\$");
        // Expected: ["", "argon2id", "v=19", "m=...,t=...,p=...", "<salt>", "<hash>"]
        if (parts.length != 6 || !"argon2id".equals(parts[1]) || !parts[2].startsWith("v=")) {
            return false;
        }
        try {
            int version = Integer.parseInt(parts[2].substring(2));
            if (version != ARGON2_VERSION) {
                return false;
            }
            int memoryKib = -1;
            int iterations = -1;
            int parallelism = -1;
            for (String kv : parts[3].split(",")) {
                if (kv.startsWith("m=")) {
                    memoryKib = Integer.parseInt(kv.substring(2));
                } else if (kv.startsWith("t=")) {
                    iterations = Integer.parseInt(kv.substring(2));
                } else if (kv.startsWith("p=")) {
                    parallelism = Integer.parseInt(kv.substring(2));
                } else {
                    return false;
                }
            }
            if (memoryKib < 8 || memoryKib > 1_048_576
                    || iterations < 1 || iterations > 100
                    || parallelism < 1 || parallelism > 64) {
                return false;
            }

            byte[] salt = B64_DECODER.decode(parts[4]);
            byte[] expectedHash = B64_DECODER.decode(parts[5]);
            if (salt.length < 8 || salt.length > 64 || expectedHash.length < 16 || expectedHash.length > 64) {
                return false;
            }

            byte[] actualHash = deriveArgon2id(
                    password, salt, version, memoryKib, iterations, parallelism, expectedHash.length);
            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean verifyLegacyPbkdf2(String password, String encodedHash) {
        String[] parts = encodedHash.split("-");
        if (parts.length != 2) {
            return false;
        }
        try {
            byte[] expectedHash = HexFormat.of().parseHex(parts[0]);
            byte[] salt = HexFormat.of().parseHex(parts[1]);
            if (expectedHash.length != HASH_BYTES || salt.length != SALT_BYTES) {
                return false;
            }
            byte[] actualHash = deriveLegacyPbkdf2(password, salt);
            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static byte[] deriveArgon2id(
            String password,
            byte[] salt,
            int version,
            int memoryKib,
            int iterations,
            int parallelism,
            int hashLength) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(version)
                .withMemoryAsKB(memoryKib)
                .withIterations(iterations)
                .withParallelism(parallelism)
                .withSalt(salt)
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] output = new byte[hashLength];
        generator.generateBytes(password.getBytes(StandardCharsets.UTF_8), output);
        return output;
    }

    private static byte[] deriveLegacyPbkdf2(String password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, LEGACY_PBKDF2_ITERATIONS, LEGACY_PBKDF2_BITS);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance(LEGACY_PBKDF2_ALG);
            return skf.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PBKDF2WithHmacSHA512 unavailable in JVM.", ex);
        } finally {
            spec.clearPassword();
        }
    }
}
